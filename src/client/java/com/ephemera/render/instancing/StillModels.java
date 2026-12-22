package com.ephemera.render.instancing;

import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.platform.ModelSubmitUv;
import com.ephemera.render.culling.DrawDistanceLimits;
import com.ephemera.render.culling.RenderStatePool;
import com.ephemera.render.gui.WorldPreparedTextCache;
import com.ephemera.visuals.DynamicLightTracker;
import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.blockentity.AbstractSignRenderer;
import net.minecraft.client.renderer.blockentity.BannerRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.blockentity.DecoratedPotRenderer;
import net.minecraft.client.renderer.blockentity.HangingSignRenderer;
import net.minecraft.client.renderer.blockentity.ShulkerBoxRenderer;
import net.minecraft.client.renderer.blockentity.SkullBlockRenderer;
import net.minecraft.client.renderer.blockentity.StandingSignRenderer;
import net.minecraft.client.renderer.blockentity.state.BannerRenderState;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.blockentity.state.DecoratedPotRenderState;
import net.minecraft.client.renderer.blockentity.state.ShulkerBoxRenderState;
import net.minecraft.client.renderer.blockentity.state.SignRenderState;
import net.minecraft.client.renderer.blockentity.state.SkullBlockRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.SkullBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * Chests, heads, banners, pots, shulker boxes and signs that stand still.
 *
 * <p>The first frame of a client tick runs the game's own renderer and keeps the finished instance
 * records, or finds that the last ones still hold. The other frames of that tick copy those records,
 * moved by however far the camera has moved since, and skip everything in between. While frames are
 * very short, the first few after a tick share its work. A tick is the longest anything here can go unseen,
 * because the game itself changes these blocks once per tick. Banners wave between ticks, so the
 * pose of their cloth is computed for every frame.
 *
 * <p>Anything unusual takes the ordinary way: an opening chest, a block being broken, a moving light
 * nearby, or a renderer another mod has changed. Render thread only.
 */
public final class StillModels {
	/** {@code -Dephemera.stillModels=false} for finding out whether a problem comes from here. */
	private static final boolean ENABLED = !"false".equals(System.getProperty("ephemera.stillModels"));
	private static final int HEADER_LONGS = 4;
	private static final int PART_LONGS = 8;
	private static final int MAX_KINDS = 1024;
	/** With frames this short, the checks after a tick take turns over as many frames. */
	private static final long SHORT_FRAME_NS = 2_000_000L;
	private static final int TURNS = 8;
	private static final int RETRY_TICKS = 20;
	/** Farther than any model, so blended kinds sort before everything they could hide behind. */
	private static final double BEHIND_EVERYTHING = 1.0e6;

	/** Implemented by {@link BlockEntity}. */
	public interface Holder {
		@Nullable Still ephemera$still();

		void ephemera$still(@Nullable Still still);
	}

	/** Implemented by {@code LevelRenderState}. */
	public interface FrameHolder {
		Frame ephemera$stillModels();
	}

	/** Models that share a draw. */
	private static final class Kind {
		final RenderType renderType;
		final Model<?> model;
		final ModelGeometry geometry;
		final int order;
		@Nullable Many many;

		Kind(RenderType renderType, Model<?> model, ModelGeometry geometry, int order) {
			this.renderType = renderType;
			this.model = model;
			this.geometry = geometry;
			this.order = order;
		}
	}

	/** One model of a block: its instance record as it was at {@link Still#x}. */
	private static final class Item {
		final Kind kind;
		final ModelFeatureRenderer.Submit<?> submit;
		final long[] data;
		/** The cloth of a banner. */
		final boolean waves;
		/** A layer with the same pose, whose parts are copied instead. */
		final @Nullable Item posedBy;
		/** Of the cloth, as last posed. */
		float phase;

		Item(Kind kind, ModelFeatureRenderer.Submit<?> submit, long[] data, boolean waves, @Nullable Item posedBy) {
			this.kind = kind;
			this.submit = submit;
			this.data = data;
			this.waves = waves;
			this.posedBy = posedBy;
		}
	}

	/** What a block entity looks like during one tick. */
	public static final class Still {
		private int turn;
		private int tick;
		/** After a renderer whose result could not be kept: no new attempt before this tick. */
		private int retry;
		private int generation;
		private @Nullable BlockState state;
		private @Nullable BlockEntityRenderer<?, ?> renderer;
		/** Null when the block needs the ordinary way this tick. */
		private Item @Nullable [] items;
		private List<StillText.Side> text = List.of();
		/** What the records were made from. */
		private @Nullable BlockEntityRenderState from;
		/** Of a banner, at the start of {@link #gameTime}. */
		private float phase;
		private long gameTime;
		/** Camera position the records are relative to. */
		private double x, y, z;
	}

	/** Every visible model of one kind. Stands in for the state of a single submit. */
	public static final class Many {
		private Kind kind;
		private @Nullable Frame owner;
		private Item[] items = new Item[16];
		private float[] offsets = new float[48];
		private int size;

		RenderType renderType() {
			return kind.renderType;
		}

		ModelGeometry geometry() {
			return kind.geometry;
		}

		public int size() {
			return size;
		}

		private void add(Item item, float x, float y, float z) {
			if (size == items.length) {
				items = java.util.Arrays.copyOf(items, size * 2);
				offsets = java.util.Arrays.copyOf(offsets, size * 6);
			}
			int at = size * 3;
			offsets[at] = x;
			offsets[at + 1] = y;
			offsets[at + 2] = z;
			items[size++] = item;
		}

		/** Writes every instance record to {@code address}. */
		void write(long address) {
			for (int i = 0; i < size; i++) {
				long[] data = items[i].data;
				copy(data, address, offsets[i * 3], offsets[i * 3 + 1], offsets[i * 3 + 2]);
				address += (long) data.length << 3;
			}
		}

		/** The submit the game would have made for one of them. */
		public ModelFeatureRenderer.Submit<?> submit(int i) {
			ModelFeatureRenderer.Submit<?> submit = items[i].submit;
			PoseStack.Pose pose = submit.pose().copy();
			pose.pose().translateLocal(offsets[i * 3], offsets[i * 3 + 1], offsets[i * 3 + 2]);
			return moved(submit, pose, items[i]);
		}

		@SuppressWarnings("unchecked")
		private static <S> ModelFeatureRenderer.Submit<S> moved(ModelFeatureRenderer.Submit<S> submit, PoseStack.Pose pose, Item item) {
			return ModelSubmitUv.with(submit, pose, item.waves ? (S) (Object) item.phase : submit.state());
		}

		private void clear() {
			java.util.Arrays.fill(items, 0, size, null);
			size = 0;
			if (kind.many == this) kind.many = null;
			kind = null;
			owner = null;
		}
	}

	/** The still models of one frame, from extraction to drawing. */
	public static final class Frame {
		private final ArrayList<Many> used = new ArrayList<>();
		private final ArrayList<Many> spare = new ArrayList<>();
		private final PoseStack pose = new PoseStack();
		private final StillText.Frame text = new StillText.Frame();
		private boolean active;
		private int tick;
		/** Records of the last tick whose turn is later than this may still be drawn. */
		private int turn;
		private long lastNs;
		private float partial;
		private long gameTime;
		private double x, y, z;
		private Vec3 camera = Vec3.ZERO;

		/** Before the first block entity of the frame. */
		public void begin(Vec3 camera, float partial, long gameTime) {
			clear();
			if (full || cacheGeneration != ModelGeometryCache.generation() || textGeneration != WorldPreparedTextCache.generation()) {
				cacheGeneration = ModelGeometryCache.generation();
				textGeneration = WorldPreparedTextCache.generation();
				invalidate();
			}
			active = ENABLED && complete() && PLAIN_DISPATCHER && !moved && ModelInstancing.ready();
			if (InstancingPolicy.TRACE && !active) InstancingPolicy.trace("still models: " + (ModelInstancing.ready() ? "another mod changes block entities" : "not ready"));
			this.camera = camera;
			this.partial = partial;
			this.gameTime = gameTime;
			long now = System.nanoTime();
			turn = now - lastNs > SHORT_FRAME_NS ? TURNS : tick == ticks ? turn + 1 : 0;
			lastNs = now;
			tick = ticks;
			x = camera.x;
			y = camera.y;
			z = camera.z;
		}

		/** Whether the block entity is drawn, or left out, without the ordinary way. */
		public boolean takes(BlockEntity entity) {
			Still still;
			if (!active || (still = ((Holder) entity).ephemera$still()) == null || still.items == null
					|| still.tick != tick && (still.tick != tick - 1 || still.turn <= turn)
					|| still.generation != generation || still.state != entity.getBlockState() || lit(entity)) {
				return false;
			}
			if (inReach(entity, still.renderer)) add(still);
			return true;
		}

		@SuppressWarnings("unchecked")
		private boolean inReach(BlockEntity entity, BlockEntityRenderer<?, ?> renderer) {
			return !DrawDistanceLimits.hides(entity) && ((BlockEntityRenderer<BlockEntity, ?>) renderer).shouldRender(entity, camera);
		}

		/** Keeps what the game's renderer makes of {@code state}, and draws it. False if it moves. */
		public boolean keep(BlockEntity entity, BlockEntityRenderState state, BlockEntityRenderDispatcher dispatcher, CameraRenderState view) {
			if (!active || recording) return false;
			Holder holder = (Holder) entity;
			Still still = holder.ephemera$still();
			// One attempt per tick.
			if (still != null && still.tick == tick && still.generation == generation && still.state == entity.getBlockState()) return false;
			BlockEntityRenderer<?, ?> renderer = dispatcher.getRenderer(entity);
			if (renderer == null || !PLAIN_RENDERER.get(renderer.getClass())) {
				if (InstancingPolicy.TRACE && renderer != null) InstancingPolicy.trace("still models: ordinary " + renderer.getClass().getName());
				return false;
			}
			if (still == null) {
				still = new Still();
				holder.ephemera$still(still);
			}
			boolean rests = standsStill(state, partial) && !lit(entity);
			boolean current = rests && still.items != null && still.generation == generation && still.state == entity.getBlockState()
				&& still.renderer == renderer && same(still.from, state);
			still.tick = tick;
			if (state instanceof BannerRenderState banner) {
				still.phase = banner.phase - partial / 100f;
				still.gameTime = gameTime;
			}
			if (current) {
				add(still);
				RenderStatePool.stageBlockEntity(state);
				return true;
			}
			// Recording may fail halfway.
			still.items = null;
			if (still.from != null) RenderStatePool.stageBlockEntity(still.from);
			still.from = null;
			if (!rests || still.retry - tick > 0 && still.generation == generation) return false;
			still.generation = generation;
			still.state = entity.getBlockState();
			still.turn = turnOf(still.state);
			still.renderer = renderer;
			still.x = x;
			still.y = y;
			still.z = z;
			still.items = record(still, renderer, state, view);
			if (still.items == null) {
				still.retry = tick + RETRY_TICKS;
				if (InstancingPolicy.TRACE) InstancingPolicy.trace("still models: not recordable " + renderer.getClass().getName());
				return false;
			}
			still.from = state;
			still.retry = tick;
			add(still);
			return true;
		}

		private void add(Still still) {
			float dx = (float) (still.x - x), dy = (float) (still.y - y), dz = (float) (still.z - z);
			if (!still.text.isEmpty()) text.add(still.text, dx, dy, dz);
			for (Item item : still.items) {
				if (item.waves) wave(item, still.phase + (Math.floorMod(gameTime - still.gameTime, 100L) + partial) / 100f);
				Many many = item.kind.many;
				if (many == null || many.owner != this) many = open(item.kind);
				many.add(item, dx, dy, dz);
			}
		}

		private Many open(Kind kind) {
			Many many = spare.isEmpty() ? new Many() : spare.remove(spare.size() - 1);
			many.kind = kind;
			many.owner = this;
			kind.many = many;
			used.add(many);
			return many;
		}

		/** One submit per kind. */
		public void submit(SubmitNodeCollector collector, PoseStack base) {
			// Another mod draws the world elsewhere. From the next frame on, nothing is left out for this.
			if ((base.last().pose().properties() & Matrix4fc.PROPERTY_IDENTITY) == 0 && !base.last().pose().equals(IDENTITY)) moved = true;
			text.submit(collector, pose);
			if (used.isEmpty()) return;
			pose.pushPose();
			try {
				pose.translate(0.0, BEHIND_EVERYTHING, 0.0);
				for (int i = 0, n = used.size(); i < n; i++) {
					Many many = used.get(i);
					ModelSubmitUv.submitMany(collector.order(many.kind.order), pose, many.kind.model, many.kind.renderType, many);
				}
			} finally {
				pose.popPose();
			}
		}

		public void clear() {
			text.clear();
			for (int i = used.size() - 1; i >= 0; i--) {
				Many many = used.get(i);
				many.clear();
				if (many.items.length <= 4096 && spare.size() < 256) spare.add(many);
			}
			used.clear();
		}
	}

	private static final ClassValue<Boolean> PLAIN_RENDERER = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			return (type == ChestRenderer.class || type == SkullBlockRenderer.class || type == DecoratedPotRenderer.class
				|| type == BannerRenderer.class || type == ShulkerBoxRenderer.class
				|| (type == StandingSignRenderer.class || type == HangingSignRenderer.class) && StillModels.copiesText()
					&& !ClientMixinIntrospection.hasForeignMethodHooks(AbstractSignRenderer.class))
				&& !ClientMixinIntrospection.hasForeignMethodHooks(type);
		}
	};

	private static final boolean PLAIN_DISPATCHER = !ClientMixinIntrospection.hasHooksBesidesFabric(BlockEntityRenderDispatcher.class);
	private static final Matrix4fc IDENTITY = new Matrix4f();
	private static final ArrayList<Kind> KINDS = new ArrayList<>();
	private static final ArrayList<StillText.Line> LINES = new ArrayList<>();
	private static final SubmitNodeStorage RECORDER = new SubmitNodeStorage() {
		@Override
		public void submitText(PoseStack pose, float x, float y, FormattedCharSequence string, boolean dropShadow,
				Font.DisplayMode mode, int light, int color, int background, int outline) {
			LINES.add(new StillText.Line(new Matrix4f(pose.last().pose()), x, y, string, dropShadow, mode, light, color, background, outline));
		}
	};
	private static final ArrayList<SubmitNode> RECORDED = new ArrayList<>();
	private static final IntArrayList ORDERS = new IntArrayList();
	private static final float[] UV = new float[4];
	private static boolean recording;
	/** No room for another kind: starts over with the next frame. */
	private static boolean full;
	private static boolean moved;
	private static int nextTurn;
	private static int ticks;
	/** Never drawn from: stands in where {@code LevelRenderState} could not be extended. */
	private static final Frame NONE = new Frame();
	private static int generation;
	private static int cacheGeneration;
	private static long textGeneration;
	private static long scratch;
	private static long scratchBytes;

	private StillModels() {}

	/** At the start of every client tick, also while the server freezes its own. */
	public static void tick() {
		ticks++;
	}

	public static Frame frame(Object levelRenderState) {
		return levelRenderState instanceof FrameHolder holder ? holder.ephemera$stillModels() : NONE;
	}

	/** Leaving a block out is only safe when everything that draws it instead is there. */
	private static boolean complete() {
		return MixinHealth.isApplied("MinecraftStillTickMixin") && MixinHealth.isApplied("BlockEntityStillMixin")
			&& MixinHealth.isApplied("LevelRenderStateStillMixin") && MixinHealth.isApplied("LevelRendererStillMixin")
			&& MixinHealth.isApplied("ModelFeatureRendererInstancingMixin");
	}

	/** Both halves of a large chest take the first turn, so that their light changes together. */
	private static int turnOf(BlockState state) {
		return state.hasProperty(ChestBlock.TYPE) && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE ? 0 : nextTurn++ & TURNS - 1;
	}

	/** Models, textures or the world changed: nothing recorded so far may be drawn again. */
	public static void invalidate() {
		generation++;
		full = false;
		KINDS.clear();
	}

	/** True while the writing on both sides of a sign is wanted, whichever the camera can see. */
	public static boolean recording() {
		return recording;
	}

	private static boolean copiesText() {
		return MixinHealth.isApplied("TextFeatureRendererCacheMixin") && !MixinHealth.hasFailed("TextFeatureRendererCacheMixin");
	}

	private static boolean lit(BlockEntity entity) {
		if (!DynamicLightTracker.hasActiveEmitters()) return false;
		BlockPos at = entity.getBlockPos();
		double x = at.getX() + 0.5, y = at.getY() + 0.5, z = at.getZ() + 0.5;
		return DynamicLightTracker.mightAffectSegment(x, y, z, x, y, z);
	}

	/** Lids and wobbles interpolate, so at partial tick zero a motion that just began still reads as rest. */
	static boolean standsStill(BlockEntityRenderState state, float partial) {
		if (state.breakProgress != null) return false;
		return switch (state) {
			case ChestRenderState chest -> chest.open == 0f && partial > 0f;
			case ShulkerBoxRenderState box -> box.progress == 0f && partial > 0f;
			case SkullBlockRenderState skull -> skull.skullType != SkullBlock.Types.DRAGON && skull.skullType != SkullBlock.Types.PIGLIN;
			case DecoratedPotRenderState pot -> pot.wobbleProgress > 1f || pot.wobbleProgress == 0f && partial > 0f;
			case BannerRenderState banner -> true;
			case SignRenderState sign -> true;
			default -> false;
		};
	}

	/** Whether two resting states of one block look the same. The block state and the renderer are equal already. */
	static boolean same(@Nullable BlockEntityRenderState a, BlockEntityRenderState b) {
		if (a == null || a.getClass() != b.getClass() || a.lightCoords != b.lightCoords) return false;
		return switch (b) {
			case ChestRenderState chest -> chest.material == ((ChestRenderState) a).material;
			case ShulkerBoxRenderState box -> box.color == ((ShulkerBoxRenderState) a).color;
			case SkullBlockRenderState skull -> skull.renderType == ((SkullBlockRenderState) a).renderType;
			case DecoratedPotRenderState pot -> pot.direction == ((DecoratedPotRenderState) a).direction
				&& pot.decorations.equals(((DecoratedPotRenderState) a).decorations);
			case BannerRenderState banner -> banner.baseColor == ((BannerRenderState) a).baseColor
				&& banner.patterns.equals(((BannerRenderState) a).patterns);
			case SignRenderState sign -> {
				SignRenderState old = (SignRenderState) a;
				yield sign.frontText == old.frontText && sign.backText == old.backText && sign.drawOutline == old.drawOutline
					&& sign.isTextFilteringEnabled == old.isTextFilteringEnabled;
			}
			default -> false;
		};
	}

	@SuppressWarnings("unchecked")
	private static Item @Nullable [] record(Still still, BlockEntityRenderer<?, ?> renderer, BlockEntityRenderState state,
			CameraRenderState view) {
		PoseStack pose = new PoseStack();
		BlockPos at = state.blockPos;
		pose.translate(at.getX() - still.x, at.getY() - still.y, at.getZ() - still.z);
		still.text = List.of();
		recording = true;
		try {
			((BlockEntityRenderer<?, BlockEntityRenderState>) renderer).submit(state, pose, RECORDER, view);
			for (Int2ObjectMap.Entry<SubmitNodeCollection> entry : RECORDER.getSubmitsPerOrder().int2ObjectEntrySet()) {
				for (FeatureRenderPhase<?> phase : entry.getValue().allPhases()) {
					phase.sortInto((submit, ordered) -> RECORDED.add(submit));
				}
				while (ORDERS.size() < RECORDED.size()) ORDERS.add(entry.getIntKey());
			}
			if (state instanceof SignRenderState) {
				List<StillText.Side> text = StillText.record(LINES);
				if (text == null) return null;
				still.text = text;
			} else if (RECORDED.isEmpty() || !LINES.isEmpty()) {
				return null;
			}
			return items(state instanceof BannerRenderState);
		} finally {
			recording = false;
			LINES.clear();
			// Also hands the empty collections back.
			RECORDER.drainPhases(phase -> phase.sortInto((submit, ordered) -> {}));
			RECORDED.clear();
			ORDERS.clear();
		}
	}

	private static Item @Nullable [] items(boolean banner) {
		Item[] items = new Item[RECORDED.size()];
		for (int i = 0; i < items.length; i++) {
			if (!(RECORDED.get(i) instanceof ModelFeatureRenderer.Submit<?> submit) || !ModelInstancing.instanceable(submit, UV)) return null;
			ModelGeometry geometry = ModelGeometryCache.geometry(submit.model().root());
			if (geometry == null) return null;
			Kind kind = kind(submit.renderType(), submit.model(), geometry, ORDERS.getInt(i));
			if (kind == null) return null;
			// The submit's own pose belongs to this frame.
			ModelFeatureRenderer.Submit<?> kept = withPose(submit, submit.pose().copy());
			boolean waves = banner && kept.state() instanceof Float;
			Item posedBy = null;
			for (int j = 0; j < i; j++) {
				Item other = items[j];
				if (other.posedBy == null && other.kind.geometry == geometry && other.submit.state().equals(kept.state())
						&& other.submit.pose().pose().equals(kept.pose().pose())) {
					posedBy = other;
					break;
				}
			}
			// A pattern shows on the cloth under it, which has to be here too.
			if (InstancedGpu.classify(submit.renderType()) == ModelInstancing.PATTERN
					&& (posedBy == null || InstancedGpu.classify(posedBy.kind.renderType) != ModelInstancing.INSTANCEABLE)) return null;
			items[i] = new Item(kind, kept, capture(kept, geometry), waves, posedBy);
		}
		return items;
	}

	private static <S> ModelFeatureRenderer.Submit<S> withPose(ModelFeatureRenderer.Submit<S> submit, PoseStack.Pose pose) {
		return ModelSubmitUv.with(submit, pose, submit.state());
	}

	private static @Nullable Kind kind(RenderType renderType, Model<?> model, ModelGeometry geometry, int order) {
		// Not by model: the game wraps the parts of a pot in new ones every time.
		for (int i = KINDS.size() - 1; i >= 0; i--) {
			Kind kind = KINDS.get(i);
			if (kind.renderType == renderType && kind.geometry == geometry && kind.order == order) return kind;
		}
		if (KINDS.size() == MAX_KINDS) {
			full = true;
			return null;
		}
		Kind kind = new Kind(renderType, model, geometry, order);
		KINDS.add(kind);
		return kind;
	}

	private static long scratch(long bytes) {
		if (bytes > scratchBytes) {
			long grown = MemoryUtil.nmemRealloc(scratch, bytes);
			if (grown == 0L) throw new OutOfMemoryError("Ephemera still models");
			scratch = grown;
			scratchBytes = bytes;
		}
		return scratch;
	}

	private static <S> long[] capture(ModelFeatureRenderer.Submit<S> submit, ModelGeometry geometry) {
		long[] data = new long[HEADER_LONGS + PART_LONGS * geometry.drawableParts];
		submit.model().setupAnim(submit.state());
		read(submit, geometry, data, 0);
		return data;
	}

	private static void read(ModelFeatureRenderer.Submit<?> submit, ModelGeometry geometry, long[] data, int from) {
		long address = scratch((long) data.length << 3);
		ModelPoseCapture.write(geometry, submit.pose(), address, submit.tintedColor(), submit.lightCoords(), submit.overlayCoords(), UV);
		for (int i = from; i < data.length; i++) data[i] = MemoryUtil.memGetLong(address + ((long) i << 3));
	}

	/** Poses the cloth of a banner for this frame. */
	@SuppressWarnings("unchecked")
	private static void wave(Item item, float phase) {
		item.phase = phase;
		if (item.posedBy != null) {
			System.arraycopy(item.posedBy.data, HEADER_LONGS, item.data, HEADER_LONGS, item.data.length - HEADER_LONGS);
			return;
		}
		((Model<Object>) item.submit.model()).setupAnim(phase);
		read(item.submit, item.kind.geometry, item.data, HEADER_LONGS);
	}

	/** Copies a record, moving each part: the fourth float of every matrix row is its translation. */
	static void copy(long[] data, long address, float x, float y, float z) {
		for (int i = 0; i < HEADER_LONGS; i++) MemoryUtil.memPutLong(address + ((long) i << 3), data[i]);
		for (int i = HEADER_LONGS; i < data.length; i += PART_LONGS) {
			long a = address + ((long) i << 3);
			long last = data[i + 7];
			boolean drawn = last >>> 32 != 0L;
			MemoryUtil.memPutLong(a, data[i]);
			MemoryUtil.memPutLong(a + 8, drawn ? moved(data[i + 1], x) : 0L);
			MemoryUtil.memPutLong(a + 16, data[i + 2]);
			MemoryUtil.memPutLong(a + 24, drawn ? moved(data[i + 3], y) : 0L);
			MemoryUtil.memPutLong(a + 32, data[i + 4]);
			MemoryUtil.memPutLong(a + 40, drawn ? moved(data[i + 5], z) : 0L);
			MemoryUtil.memPutLong(a + 48, data[i + 6]);
			MemoryUtil.memPutLong(a + 56, last);
		}
	}

	private static long moved(long pair, float by) {
		return pair & 0xFFFFFFFFL | (long) Float.floatToRawIntBits(Float.intBitsToFloat((int) (pair >>> 32)) + by) << 32;
	}
}
