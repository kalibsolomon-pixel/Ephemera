package com.ephemera.render.instancing;

import com.ephemera.core.render.InstanceRecordLayout;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.platform.ModelSubmitUv;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.jspecify.annotations.Nullable;

/**
 * CPU side of GPU-instanced entity and block-entity models.
 *
 * <p>{@code ModelFeatureRenderer.buildGroup} first preflights the whole group: a group that must
 * keep its draw order (strictly ordered, blended, outline, crumbling or EQUAL-depth such as glint)
 * stays entirely on the CPU, so CPU and GPU draws of one entity can never be interleaved wrongly.
 * In an eligible group each {@code prepareModel} either captures its pose into a {@link Batch}
 * (one per render type and geometry) or falls through to vanilla. Batches are drawn after the
 * group's CPU draws, which only reorders opaque depth-tested geometry. Render thread only.
 */
public final class ModelInstancing {
	/** Render-type classification from {@code InstancedGpu.classify}. */
	public static final int ORDER_SENSITIVE = 0, CPU_ONLY = 1, INSTANCEABLE = 2;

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
		final ArrayList<Batch> batches = new ArrayList<>(4);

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
			batches.clear();
		}
	}

	/** One prepare, execute and finish cycle of a model feature renderer. */
	public static final class Cycle {
		private final ArrayList<Batch> pool = new ArrayList<>();
		private final ArrayList<Batch> active = new ArrayList<>();
		private boolean open;
		private long texels;
		/** GPU upload state, owned by {@code InstancedGpu}. */
		public @Nullable Object gpu;
		public boolean uploaded;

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
			uploaded = false;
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
			open = false;
			texels = 0L;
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
	private static final ReferenceOpenHashSet<ModelPart> overlayExcludedRoots = new ReferenceOpenHashSet<>();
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
				if (ClientMixinIntrospection.hasForeignMethodHooks(c)) {
					return false;
				}
			}
			return true;
		}
	};

	private ModelInstancing() {}

	/**
	 * Called from the version's draw mixin as it loads. Capture stays off without it, so an
	 * instanced batch can never be recorded and then not drawn.
	 */
	public static boolean markDrawHookPresent() {
		drawHookPresent = true;
		return true;
	}

	/** Mark only after the injector actually runs. An optional injection can match zero sites. */
	private static void markScanHookPresent() {
		scanHookPresent = true;
	}

	public static void clearDispatch() {
		overlayExcludedRoots.clear();
		scanHookPresent = false;
	}

	/** EQUAL overlays must share the CPU vertex rounding of their base, even across order groups. */
	public static void scanDispatch(List<? extends SubmitNode> submits) {
		scanDispatch(submits, InstancingPolicy.modelsEnabled());
	}

	static void scanDispatch(List<? extends SubmitNode> submits, boolean enabled) {
		clearDispatch();
		if (!enabled) return;
		for (int i = 0, n = submits.size(); i < n; i++) {
			if (!(submits.get(i) instanceof ModelFeatureRenderer.Submit<?> submit)) continue;
			if (submit.sheetedDecalPose() == null && !InstancedGpu.isOrderSensitive(submit.renderType())) continue;
			Model<?> model = submit.model();
			if (model != null && model.root() != null) overlayExcludedRoots.add(model.root());
		}
		markScanHookPresent();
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
		if (!scanHookPresent || !drawHookPresent || !canReorder || submits.isEmpty() || !InstancingPolicy.modelsEnabled()
				|| (cycle.batchCount() == 0 && !InstancedGpu.hasUploadCapacity())) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace(!scanHookPresent ? "models: no dispatch scan"
				: !drawHookPresent ? "models: no draw hook" : !canReorder ? "models: strictly ordered group"
				: submits.isEmpty() ? "models: empty group" : "models: disabled or no upload capacity");
			return;
		}
		boolean any = false;
		for (int i = 0, n = submits.size(); i < n; i++) {
			ModelFeatureRenderer.Submit<?> submit = submits.get(i);
			if (submit.sheetedDecalPose() != null) {
				if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: crumbling decal in group");
				return;
			}
			int kind = InstancedGpu.classify(submit.renderType());
			if (kind == ORDER_SENSITIVE) {
				if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: order-sensitive render type " + submit.renderType());
				return;
			}
			any |= kind == INSTANCEABLE;
		}
		if (!any) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: no instanceable render type, e.g. " + submits.get(0).renderType());
			return;
		}
		plan.active = true;
		currentPlan = plan;
		currentCycle = cycle;
		validationStamp++;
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
		RenderType renderType = submit.renderType();
		if (InstancedGpu.classify(renderType) != INSTANCEABLE) {
			return false;
		}
		Model<?> model = submit.model();
		if (model == null || !isVanillaModel(model) || !ModelSubmitUv.resolve(submit, UV)) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: non-vanilla model or UV mapping " + (model == null ? null : model.getClass().getName()));
			return false;
		}
		ModelPart root = model.root();
		if (excludedByOverlay(root)) {
			if (InstancingPolicy.TRACE) InstancingPolicy.trace("models: geometry also drawn by an overlay");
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
		int texels = geometry.instanceTexels();
		// Ordinary depth-tested layers can fall back independently here. The budget only
		// grows within a cycle, and excluding this root now cannot undo an earlier capture.
		// EQUAL and decal layers were excluded dispatch-wide before any capture.
		if (cycle.texels + texels > InstancedGpu.maxInstanceTexels()) {
			return false;
		}
		Batch batch = batchFor(plan, cycle, renderType, geometry);
		long bytes = (long) texels * InstanceRecordLayout.TEXEL_BYTES;
		setupAnim(submit);
		long address = batch.data.reserve(bytes);
		try {
			ModelPoseCapture.write(geometry, submit.pose(), address, submit.tintedColor(), submit.lightCoords(),
				submit.overlayCoords(), UV);
		} catch (Throwable t) {
			batch.data.unreserve(bytes);
			if (batch.instances == 0) {
				plan.batches.remove(batch);
			}
			InstancingPolicy.disableModels("pose capture failed", t);
			return false;
		}
		batch.instances++;
		cycle.texels += texels;
		return true;
	}

	private static <S> void setupAnim(ModelFeatureRenderer.Submit<S> submit) {
		submit.model().setupAnim(submit.state());
	}

	private static Batch batchFor(Plan plan, Cycle cycle, RenderType renderType, ModelGeometry geometry) {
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
		// Vanilla prepares a render type when it opens its draw; this batch is that draw.
		batch.prepared = renderType.prepare();
		batches.add(batch);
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
