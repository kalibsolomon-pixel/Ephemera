package com.ephemera.render.instancing;

import com.ephemera.core.render.InstanceRecordLayout;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.platform.ModelSubmitUv;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * CPU side of GPU-instanced entity and block-entity models.
 *
 * <p>Before the first group, {@link #scanDispatch} looks at every submit of the frame and picks the
 * model roots that must stay on the CPU, so all layers drawn over one surface share one vertex path.
 * Then each {@code prepareModel} either captures its pose into a {@link Batch} (one per render type
 * and geometry) or falls through to vanilla.
 *
 * <p>Only geometry whose draw order cannot show is captured:
 * <ul>
 * <li>opaque, depth-tested layers. In an ordinary group they draw after the group's CPU draws.</li>
 * <li>blended entity layers that write opaque pixels only (a skin without partial alpha and an
 * opaque tint). In a strictly ordered group they draw before the CPU draws. Whatever vanilla drew
 * behind them earlier is hidden either way, and whatever is in front still blends over them.</li>
 * <li>enchantment glint, which only touches the visible surface under it (depth EQUAL, no depth
 * write), so nothing drawn between the two can tell. It draws after the captured surfaces, and only when every layer of its model is
 * captured too.</li>
 * </ul>
 * Render thread only.
 */
public final class ModelInstancing {
	/** Render-type classification from {@code InstancedGpu.classify}. */
	public static final int ORDER_SENSITIVE = 0, CPU_ONLY = 1, INSTANCEABLE = 2, GLINT = 3, BLENDED = 4,
		/** Blended onto a surface of the same shape. Only {@link StillModels} knows that surface is there. */
		PATTERN = 5;

	/** Every instance of one geometry under one render type in one group. */
	public static final class Batch {
		RenderType renderType;
		PreparedRenderType prepared;
		ModelGeometry geometry;
		int instances;
		final InstanceStaging data = new InstanceStaging();
		private long windowPeak;
		private int windowFrames;
		/** First texel of this batch in the uploaded instance buffer. */
		public int texelBase;
		/** Byte offset of this batch's info record in the uploaded info buffer. */
		public long infoOffset;

		public RenderType renderType() {
			return renderType;
		}

		public PreparedRenderType prepared() {
			return prepared;
		}

		public ModelGeometry geometry() {
			return geometry;
		}

		public int instances() {
			return instances;
		}

		public long dataAddress() {
			return data.address();
		}

		public long dataBytes() {
			return data.used();
		}

		void clear() {
			renderType = null;
			prepared = null;
			geometry = null;
			instances = 0;
			texelBase = 0;
			infoOffset = 0L;
			long used = data.used();
			if (used > windowPeak) {
				windowPeak = used;
			}
			data.reset();
			if (++windowFrames >= 240) {
				data.trim(windowPeak);
				windowPeak = 0L;
				windowFrames = 0;
			}
		}

		void free() {
			renderType = null;
			prepared = null;
			geometry = null;
			instances = 0;
			texelBase = 0;
			infoOffset = 0L;
			windowPeak = 0L;
			windowFrames = 0;
			data.free();
		}
	}

	/** Sidecar of a {@code RenderTypeFeatureRenderer.Group}. */
	public static final class Plan {
		boolean active;
		boolean strict;
		/** Batches before this index are surfaces, the rest are glint. */
		int surfaces;
		final ArrayList<Batch> batches = new ArrayList<>(4);

		/** True when the batches belong before the group's CPU draws. */
		public boolean drawsFirst() {
			return strict;
		}

		public int size() {
			return batches.size();
		}

		public Batch get(int i) {
			return batches.get(i);
		}

		public boolean isEmpty() {
			return batches.isEmpty();
		}

		public void clear() {
			active = false;
			strict = false;
			surfaces = 0;
			batches.clear();
		}
	}

	/** One prepare, execute and finish cycle of a model feature renderer. */
	public static final class Cycle {
		private final ArrayList<Batch> pool = new ArrayList<>();
		private final ArrayList<Batch> active = new ArrayList<>();
		/** Per-cycle deduplication of {@link RenderType#prepare()} while model-view and scissor stay unchanged. */
		final Reference2ObjectOpenHashMap<RenderType, PreparedRenderType> preparedTypes = new Reference2ObjectOpenHashMap<>(16);
		final Matrix4f preparedModelView = new Matrix4f();
		boolean preparedModelViewValid;
		/** Cycle-local exact-value humanoid limb pose sharing across body and armor layers. */
		final HumanoidPoseShare humanoidPoseShare = new HumanoidPoseShare();
		private boolean open;
		private long texels;
		private long unpairedTexels;
		/** GPU upload state, owned by {@code InstancedGpu}. */
		public @Nullable Object gpu;
		public boolean uploaded;

		/** Package-private helpers so {@code ItemInstancing} can reuse {@link Cycle}/{@link Plan}/{@link Batch}. */
		void addTexels(long count) {
			this.texels += count;
		}

		public int batchCount() {
			return active.size();
		}

		public Batch batch(int i) {
			return active.get(i);
		}

		public long texels() {
			return texels;
		}

		Batch acquire() {
			Batch batch = pool.isEmpty() ? new Batch() : pool.remove(pool.size() - 1);
			active.add(batch);
			return batch;
		}

		void begin() {
			if (open) {
				return;
			}
			open = true;
			texels = 0L;
			unpairedTexels = 0L;
			uploaded = false;
			preparedTypes.clear();
			preparedModelViewValid = false;
			humanoidPoseShare.clear();
			ModelGeometryCache.applyPendingClear();
		}

		/** Returns every batch to the pool in reverse order so each batch reuses its own staging next frame. */
		public void finish() {
			for (int i = active.size() - 1; i >= 0; i--) {
				Batch batch = active.get(i);
				if (pool.size() < 256) {
					batch.clear();
					pool.add(batch);
				} else {
					batch.free();
				}
			}
			active.clear();
			preparedTypes.clear();
			preparedModelViewValid = false;
			humanoidPoseShare.clear();
			forgetPoses();
			open = false;
			texels = 0L;
			unpairedTexels = 0L;
			uploaded = false;
		}
	}

	/** Implemented by {@code RenderTypeFeatureRenderer.Group}. */
	public interface PlanHolder {
		Plan ephemera$instancingPlan();

		boolean ephemera$canReorder();
	}

	/** Implemented by {@code ModelFeatureRenderer}. */
	public interface CycleHolder {
		Cycle ephemera$instancingCycle();
	}

	private static final float[] UV = new float[4];
	private static volatile boolean drawHookPresent;
	private static boolean scanHookPresent;
	/** Roots drawn by a layer that needs the CPU's vertex rounding. */
	private static final ReferenceOpenHashSet<ModelPart> overlayExcludedRoots = new ReferenceOpenHashSet<>();
	/** Roots with glint: every layer is captured, or none. */
	private static final ReferenceOpenHashSet<ModelPart> glintRoots = new ReferenceOpenHashSet<>();
	/** Roots with a blended layer that stays on the CPU, and where those layers are. */
	private static final ReferenceOpenHashSet<ModelPart> cpuBlendedRoots = new ReferenceOpenHashSet<>();
	private static final LongOpenHashSet cpuBlendedPlaces = new LongOpenHashSet();
	/** Records written for surfaces with glint, so the glint copies the pose instead of computing it again. */
	private static final Long2IntOpenHashMap posed = new Long2IntOpenHashMap();
	private static final ArrayList<ModelFeatureRenderer.Submit<?>> posedSubmits = new ArrayList<>();
	private static final ArrayList<Batch> posedBatches = new ArrayList<>();
	private static final LongArrayList posedOffsets = new LongArrayList();
	/** Instance texels held back for glint roots, so a full buffer cannot split them. */
	private static long glintTexels;
	/** Instance texels of the {@link StillModels}. Their layers go to the GPU together or not at all. */
	private static long stillTexels;
	private static final int UNDECIDED = 0, YES = 1, NO = 2;
	private static int stillFits;
	private static @Nullable Plan currentPlan;
	private static @Nullable Cycle currentCycle;
	private static long validationStamp;
	private static volatile int baseModelClean = -1;
	private static Class<?> lastModelClass;
	private static boolean lastModelVanilla;
	private static final ClassValue<Boolean> VANILLA_MODEL = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			if (!type.getName().startsWith("net.minecraft.client.model.")) {
				return false;
			}
			for (Class<?> c = type; c != null && c != Model.class; c = c.getSuperclass()) {
				// Capture runs setupAnim first, so hooks that only move parts are already in the pose.
				if (ClientMixinIntrospection.hasForeignModelGeometryHooks(c)) {
					return false;
				}
			}
			return true;
		}
	};

	static {
		posed.defaultReturnValue(-1);
	}

	private ModelInstancing() {}

	/**
	 * Called from the version's draw mixin as it loads. Capture stays off without it, so an
	 * instanced batch can never be recorded and then not drawn.
	 */
	public static boolean markDrawHookPresent() {
		drawHookPresent = true;
		return true;
	}

	static boolean isDrawHookPresent() {
		return drawHookPresent;
	}

	/** Mark only after the injector actually runs. An optional injection can match zero sites. */
	private static void markScanHookPresent() {
		scanHookPresent = true;
	}

	public static void clearDispatch() {
		overlayExcludedRoots.clear();
		glintRoots.clear();
		cpuBlendedRoots.clear();
		cpuBlendedPlaces.clear();
		glintTexels = 0L;
		stillTexels = 0L;
		stillFits = UNDECIDED;
		forgetPoses();
		scanHookPresent = false;
	}

	private static void forgetPoses() {
		posed.clear();
		posedSubmits.clear();
		posedBatches.clear();
		posedOffsets.clear();
	}

	private static void rememberPose(ModelFeatureRenderer.Submit<?> submit, Batch batch, long offset) {
		posed.put(place(submit) ^ System.identityHashCode(submit.model()), posedSubmits.size());
		posedSubmits.add(submit);
		posedBatches.add(batch);
		posedOffsets.add(offset);
	}

	/** Address of the record of the same model, state, pose, normal and trusted flag, or 0. */
	private static long findPose(ModelFeatureRenderer.Submit<?> submit) {
		int i = posed.get(place(submit) ^ System.identityHashCode(submit.model()));
		if (i < 0) return 0L;
		ModelFeatureRenderer.Submit<?> base = posedSubmits.get(i);
		return base.model() == submit.model() && base.state() == submit.state()
			&& base.pose().pose().equals(submit.pose().pose())
			&& base.pose().normal().equals(submit.pose().normal())
			&& ModelPoseCapture.isPoseTrusted(base.pose()) == ModelPoseCapture.isPoseTrusted(submit.pose())
			? posedBatches.get(i).data.address() + posedOffsets.getLong(i) : 0L;
	}

	/** Layers over one surface must share its vertex rounding, even across order groups. */
	public static void scanDispatch(List<? extends SubmitNode> submits) {
		scanDispatch(submits, InstancingPolicy.modelsEnabled() && InstancedGpu.hasUploadCapacity());
	}

	static void scanDispatch(List<? extends SubmitNode> submits, boolean enabled) {
		clearDispatch();
		if (!enabled) return;
		validationStamp++;
		boolean stillValid = true;
		for (int i = 0, n = submits.size(); i < n; i++) {
			if (!(submits.get(i) instanceof ModelFeatureRenderer.Submit<?> submit)) continue;
			if (submit.state() instanceof StillModels.Many many) {
				stillTexels += (long) many.size() * many.geometry().instanceTexels();
				stillValid &= valid(many);
				continue;
			}
			boolean decal = submit.sheetedDecalPose() != null;
			// Glow outlines draw to their own target and depth, so they never touch the surface.
			if (!decal && (submit.renderType().isOutline() || !InstancedGpu.isOrderSensitive(submit.renderType()))) continue;
			Model<?> model = submit.model();
			if (model == null || model.root() == null) continue;
			ModelPart root = model.root();
			int kind = decal ? ORDER_SENSITIVE : InstancedGpu.classify(submit.renderType());
			if (kind == GLINT) {
				glintRoots.add(root);
			} else if (kind != BLENDED) {
				overlayExcludedRoots.add(root);
			} else if (!writesOpaque(submit)) {
				cpuBlendedRoots.add(root);
				cpuBlendedPlaces.add(place(submit));
			}
		}
		if (!glintRoots.isEmpty() || !cpuBlendedRoots.isEmpty()) {
			resolveLayers(submits);
		}
		if (!stillValid) {
			StillModels.invalidate();
			stillTexels = 0L;
			stillFits = NO;
		}
		markScanHookPresent();
	}

	/** Second pass: excludes roots whose layers would otherwise end up on both vertex paths. */
	private static void resolveLayers(List<? extends SubmitNode> submits) {
		long texels = 0L;
		for (int i = 0, n = submits.size(); i < n; i++) {
			if (!(submits.get(i) instanceof ModelFeatureRenderer.Submit<?> submit) || submit.state() instanceof StillModels.Many) continue;
			Model<?> model = submit.model();
			ModelPart root = model != null ? model.root() : null;
			if (root == null || overlayExcludedRoots.contains(root) || submit.renderType().isOutline()) continue;
			if (cpuBlendedRoots.contains(root)) {
				// One see-through skin must not send every other player to the CPU: they share the
				// model but stand elsewhere. Only layers of the same entity coincide.
				boolean blended = InstancedGpu.isOrderSensitive(submit.renderType())
					&& InstancedGpu.classify(submit.renderType()) == BLENDED;
				if (!blended || (writesOpaque(submit) && cpuBlendedPlaces.contains(place(submit)))) {
					overlayExcludedRoots.add(root);
					continue;
				}
			}
			if (glintRoots.contains(root)) {
				ModelGeometry geometry = capturable(submit) ? ModelGeometryCache.geometry(root) : null;
				if (geometry == null) {
					overlayExcludedRoots.add(root);
				} else {
					texels += geometry.instanceTexels();
				}
			}
		}
		if (texels > InstancedGpu.maxInstanceTexels()) {
			overlayExcludedRoots.addAll(glintRoots);
			texels = 0L;
		}
		glintTexels = texels;
	}

	/** Position of a submit, exact to the bit: layers of one entity copy the same pose. */
	private static long place(ModelFeatureRenderer.Submit<?> submit) {
		Matrix4f pose = submit.pose().pose();
		long h = Float.floatToRawIntBits(pose.m30()) * 0x9E3779B97F4A7C15L;
		h = (h ^ Float.floatToRawIntBits(pose.m31())) * 0x9E3779B97F4A7C15L;
		return (h ^ Float.floatToRawIntBits(pose.m32())) * 0x9E3779B97F4A7C15L;
	}

	private static boolean writesOpaque(ModelFeatureRenderer.Submit<?> submit) {
		return submit.tintedColor() >>> 24 == 255 && InstancedGpu.opaqueTexels(submit.renderType(), validationStamp);
	}

	/** Whether {@link #tryInstance} will take this submit, apart from the buffer budget. */
	private static boolean capturable(ModelFeatureRenderer.Submit<?> submit) {
		if (submit.sheetedDecalPose() != null) {
			return false;
		}
		int kind = InstancedGpu.classify(submit.renderType());
		if (kind != INSTANCEABLE && kind != GLINT && !(kind == BLENDED && writesOpaque(submit))) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: render type stays on the CPU " + submit.renderType());
			return false;
		}
		Model<?> model = submit.model();
		if (model == null || !isVanillaModel(model) || !ModelSubmitUv.resolve(submit, UV)) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: non-vanilla model or UV mapping " + (model == null ? null : model.getClass().getName()));
			return false;
		}
		ModelPart root = model.root();
		if (excludedByOverlay(root)) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: another layer of the model needs the CPU " + model.getClass().getName());
			return false;
		}
		ModelGeometry geometry = ModelGeometryCache.geometry(root);
		if (geometry == null) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: geometry not bakeable " + model.getClass().getName());
			return false;
		}
		if (!geometry.validate(validationStamp)) {
			ModelGeometryCache.invalidate(root);
			return false;
		}
		return true;
	}

	/** Whether recording a frame's models once and drawing them again is worthwhile right now. */
	static boolean ready() {
		return scanHookPresent && drawHookPresent && InstancingPolicy.modelsEnabled()
			&& InstancedGpu.hasUploadCapacity();
	}

	/** Like {@link #capturable}, for a model whose every layer the caller has. Fills {@code uv}. */
	static boolean instanceable(ModelFeatureRenderer.Submit<?> submit, float[] uv) {
		if (submit.sheetedDecalPose() != null || submit.model() == null) return false;
		int kind = InstancedGpu.classify(submit.renderType());
		return (kind == INSTANCEABLE || kind == PATTERN || kind == BLENDED && writesOpaque(submit))
			&& isVanillaModel(submit.model()) && ModelSubmitUv.resolve(submit, uv);
	}

	/** Whether the records still match the model and texture they were made from. */
	private static boolean valid(StillModels.Many many) {
		ModelGeometry geometry = many.geometry();
		return ModelGeometryCache.geometry(geometry.root) == geometry && geometry.validate(validationStamp)
			&& (InstancedGpu.classify(many.renderType()) != BLENDED || InstancedGpu.opaqueTexels(many.renderType(), validationStamp));
	}

	/**
	 * Copies the finished records of many models. If it returns false, the caller draws them one by
	 * one, and so it does with every other kind of this dispatch: the layers of a banner are of
	 * different kinds and must agree to the last bit.
	 */
	public static boolean tryInstance(StillModels.Many many) {
		Plan plan = currentPlan;
		Cycle cycle = currentCycle;
		ModelGeometry geometry = many.geometry();
		RenderType renderType = many.renderType();
		if (plan == null || cycle == null) return false;
		if (stillFits == UNDECIDED) {
			boolean fits = cycle.unpairedTexels + stillTexels + glintTexels <= InstancedGpu.maxInstanceTexels();
			stillFits = fits ? YES : NO;
			if (!fits) stillTexels = 0L;
		}
		if (stillFits == NO) return false;
		int count = many.size();
		long texels = (long) count * geometry.instanceTexels();
		Batch batch = batchFor(plan, cycle, renderType, geometry);
		many.write(batch.data.reserve(texels * InstanceRecordLayout.TEXEL_BYTES));
		batch.instances += count;
		cycle.texels += texels;
		// From held back to used.
		cycle.unpairedTexels += texels;
		stillTexels -= texels;
		return true;
	}

	static boolean excludedByOverlay(ModelPart root) {
		return overlayExcludedRoots.contains(root);
	}

	/** {@code buildGroup} HEAD: decides whether this group may instance at all. */
	public static void beginGroup(Cycle cycle, @Nullable Plan plan, boolean canReorder,
			List<? extends ModelFeatureRenderer.Submit<?>> submits) {
		currentPlan = null;
		currentCycle = null;
		if (plan == null) {
			return;
		}
		plan.clear();
		cycle.begin();
		if (!scanHookPresent || !drawHookPresent || submits.isEmpty() || !InstancingPolicy.modelsEnabled()) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace(!scanHookPresent ? "models: no dispatch scan"
				: !drawHookPresent ? "models: no draw hook" : submits.isEmpty() ? "models: empty group" : "models: disabled");
			return;
		}
		if (!InstancedGpu.drawsBlendedModels() && !drawsInAnyOrder(canReorder, submits)) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: group must keep its order");
			return;
		}
		plan.active = true;
		plan.strict = !canReorder;
		currentPlan = plan;
		currentCycle = cycle;
	}

	/** For versions whose glint and blended layers all stay on the CPU: keep their whole group there. */
	private static boolean drawsInAnyOrder(boolean canReorder, List<? extends ModelFeatureRenderer.Submit<?>> submits) {
		if (!canReorder) return false;
		for (int i = 0, n = submits.size(); i < n; i++) {
			ModelFeatureRenderer.Submit<?> submit = submits.get(i);
			if (submit.sheetedDecalPose() != null || InstancedGpu.classify(submit.renderType()) == ORDER_SENSITIVE) {
				return false;
			}
		}
		return true;
	}

	/** {@code buildGroup} RETURN. */
	public static void endGroup() {
		currentPlan = null;
		currentCycle = null;
	}

	/**
	 * {@code prepareModel} HEAD. Captures the submit and returns {@code true}, or returns
	 * {@code false} before touching the model so vanilla renders it unchanged.
	 */
	public static boolean tryInstance(ModelFeatureRenderer.Submit<?> submit) {
		Plan plan = currentPlan;
		Cycle cycle = currentCycle;
		if (plan == null || cycle == null) {
			return false;
		}
		if (!capturable(submit)) {
			return false;
		}
		RenderType renderType = submit.renderType();
		ModelPart root = submit.model().root();
		ModelGeometry geometry = ModelGeometryCache.geometry(root);
		int texels = geometry.instanceTexels();
		// Ordinary layers can fall back independently here. The budget only grows within a cycle,
		// and glint roots were accounted for before any capture.
		boolean glinted = glintRoots.contains(root);
		if (!glinted && cycle.unpairedTexels + texels > InstancedGpu.maxInstanceTexels() - glintTexels - stillTexels) {
			return false;
		}
		Batch batch = batchFor(plan, cycle, renderType, geometry);
		long bytes = (long) texels * InstanceRecordLayout.TEXEL_BYTES;
		boolean glint = glinted && InstancedGpu.classify(renderType) == GLINT;
		boolean isHumanoid = submit.model() instanceof HumanoidModel<?>;
		long address = batch.data.reserve(bytes);
		long recordOffset = address - batch.data.address();
		HumanoidPoseShare.Entry share = null;
		try {
			// Reserve first: it may move this batch's memory, never a different batch's, and donor
			// addresses are always resolved from batch.data.address() + offset after reserve.
			long base = glint ? findPose(submit) : 0L;
			if (base != 0L) {
				MemoryUtil.memCopy(base, address, bytes);
				ModelPoseCapture.writeHeader(address, submit.tintedColor(), submit.lightCoords(), submit.overlayCoords(), UV);
			} else {
				setupAnim(submit);
				share = (isHumanoid && geometry.hasSemanticLimbs && submit.state() != null)
					? cycle.humanoidPoseShare.lookupOrAllocate(submit.state(), submit.pose(), ModelPoseCapture.isPoseTrusted(submit.pose()))
					: null;
				if (share != null) {
					ModelPoseCapture.writeWithShare(geometry, submit.pose(), address, submit.tintedColor(), submit.lightCoords(),
						submit.overlayCoords(), UV, batch.data, recordOffset, share);
				} else {
					ModelPoseCapture.write(geometry, submit.pose(), address, submit.tintedColor(), submit.lightCoords(),
						submit.overlayCoords(), UV);
				}
				if (glinted && !glint) {
					rememberPose(submit, batch, recordOffset);
				}
			}
		} catch (Throwable t) {
			if (share != null) {
				share.clear();
			}
			forgetPoses();
			batch.data.unreserve(bytes);
			if (batch.instances == 0) {
				int idx = plan.batches.indexOf(batch);
				if (idx >= 0) {
					if (idx < plan.surfaces) plan.surfaces--;
					plan.batches.remove(idx);
				}
			}
			currentPlan = null;
			currentCycle = null;
			InstancingPolicy.disableModels("pose capture failed", t);
			return false;
		}
		batch.instances++;
		cycle.texels += texels;
		if (!glinted) cycle.unpairedTexels += texels;
		return true;
	}

	private static <S> void setupAnim(ModelFeatureRenderer.Submit<S> submit) {
		submit.model().setupAnim(submit.state());
	}

	static Batch batchFor(Plan plan, Cycle cycle, RenderType renderType, ModelGeometry geometry) {
		ArrayList<Batch> batches = plan.batches;
		for (int i = batches.size() - 1; i >= 0; i--) {
			Batch batch = batches.get(i);
			if (batch.renderType == renderType && batch.geometry == geometry) {
				return batch;
			}
		}
		Batch batch = cycle.acquire();
		batch.renderType = renderType;
		batch.geometry = geometry;
		// Deduplicate RenderType.prepare() across groups/geometries within this single frame cycle.
		batch.prepared = InstancedGpu.prepareModelRenderType(cycle, renderType);
		int kind = InstancedGpu.classify(renderType);
		if (kind == GLINT || kind == PATTERN) {
			batches.add(batch);
		} else {
			batches.add(plan.surfaces++, batch);
		}
		return batch;
	}

	static boolean isVanillaModel(Model<?> model) {
		int base = baseModelClean;
		if (base < 0) {
			boolean clean = !ClientMixinIntrospection.hasForeignMethodHooks(Model.class)
				&& !ClientMixinIntrospection.hasForeignMethodHooks(ModelPart.class)
				&& !ClientMixinIntrospection.hasForeignMethodHooks(ModelPart.Cube.class);
			base = clean ? 1 : 0;
			baseModelClean = base;
		}
		if (base == 0) {
			return false;
		}
		Class<?> type = model.getClass();
		if (type == lastModelClass) {
			return lastModelVanilla;
		}
		boolean vanilla = VANILLA_MODEL.get(type);
		lastModelClass = type;
		lastModelVanilla = vanilla;
		return vanilla;
	}
}
