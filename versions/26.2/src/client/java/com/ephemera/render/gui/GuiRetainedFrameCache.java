package com.ephemera.render.gui;

import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.mixin.client.gui.GuiTextRenderStateAccess;
import com.ephemera.mixin.client.gui.TrackingItemStackRenderStateAccess;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.client.renderer.state.gui.TiledBlitRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;
import org.joml.Matrix3x2fc;

/**
 * Exact deep-copy snapshot and structural matcher for retained static-frame {@code GuiRenderer}
 * replay. All mutable poses, node lists, text sequences, and item identity lists are copied into
 * reusable flat arrays (zero per-frame allocations after warmup). Never retains frames containing
 * custom modded {@code GuiElementRenderState}s, picture-in-picture renderers, oversized items,
 * obfuscated ({@code §k}) text, or closed textures. A cheap structural pre-scan rejects such frames
 * before any deep copying, and {@link Backoff} stops attempting capture for 2 s once most frames miss.
 */
public final class GuiRetainedFrameCache {
	private static final int KIND_BLIT = 0;
	private static final int KIND_COLOR_RECT = 1;
	private static final int KIND_TILED_BLIT = 2;
	private static final int MAX_ELEMENTS = 4096;
	private static final int MAX_ITEMS = 256;
	private static final int MAX_TEXTS = 512;
	private static final int MAX_TEXT_CHARS = 8192;

	// Render-thread slot recording hook active only during a candidate miss frame's prepare().
	private static GuiRetainedFrameCache activeSlotRecorder;

	public static void onAtlasSlotLookup(GuiItemAtlas.SlotView slotView) {
		GuiRetainedFrameCache rec = activeSlotRecorder;
		if (rec != null) {
			rec.recordAtlasSlot(slotView);
		}
	}

	private boolean valid;
	private boolean capturing;
	private int winWidth, winHeight, guiScale;
	private int firstStratumAfterBlur;
	private boolean skipTextSortWork;
	private boolean fastLtrText;
	private GuiItemAtlas itemAtlas;
	private long invalidatorEpoch;

	// Node tree shape: for each node, stores 4 ints: [stratumStartFlag, elemCount, itemCount, textCount].
	private int nodeCount;
	private int[] nodeShape = new int[64];

	// Elements (flat deep-copied arrays)
	private int elemCount;
	private byte[] elemKind = new byte[64];
	private RenderPipeline[] elemPipeline = new RenderPipeline[64];
	private GpuTextureView[] elemTex0 = new GpuTextureView[64];
	private GpuTextureView[] elemTex1 = new GpuTextureView[64];
	private GpuTextureView[] elemTex2 = new GpuTextureView[64];
	private GpuSampler[] elemSamp0 = new GpuSampler[64];
	private GpuSampler[] elemSamp1 = new GpuSampler[64];
	private GpuSampler[] elemSamp2 = new GpuSampler[64];
	// 18 ints per element: 6 pose raw bits, x0,y0,x1,y1, u0/col1, u1/col2, v0/tileW, v1/tileH, color/0, scissor(5), bounds(5) -> 25 ints
	private int[] elemInts = new int[64 * 25];

	// Items (flat deep-copied arrays + recorded SlotViews)
	private int itemCount;
	// 18 ints per item: 6 pose raw bits, x, y, scissor(5), bounds(5)
	private int[] itemInts = new int[32 * 18];
	private int[] itemIdOffset = new int[32];
	private int[] itemIdLength = new int[32];
	private int itemIdTotal;
	private Object[] itemIdElements = new Object[128];
	// Cached check that both atlas invalidation mixins applied (DynamicAtlasAllocatorMixin yields to polytone).
	private static volatile int staticAtlasSkipEligible = -1;

	private static boolean canSkipStaticAtlasLookup() {
		int s = staticAtlasSkipEligible;
		if (s >= 0) {
			return s == 1;
		}
		boolean ok = MixinHealth.isApplied("DynamicAtlasAllocatorMixin")
				&& MixinHealth.isApplied("GuiItemAtlasMixin")
				&& !ClientMixinIntrospection.hasForeignMixins(GuiItemAtlas.class)
				&& !ClientMixinIntrospection.hasForeignMixins(DynamicAtlasAllocator.class);
		staticAtlasSkipEligible = ok ? 1 : 0;
		return ok;
	}

	// Recorded SlotViews from prepareItemElements (verified via itemAtlas.getOrUpdate on every hit for animated/foil items!)
	private int recordedSlotCount;
	private boolean slotOverflow;
	private boolean[] itemNeedsRefresh = new boolean[32];
	private GpuTextureView[] itemSlotView = new GpuTextureView[32];
	private int[] itemSlotUvs = new int[32 * 4];

	// Texts (flat deep-copied arrays)
	private int textCount;
	private Font[] textFont = new Font[32];
	private Font.PreparedText[] textPrepared = new Font.PreparedText[32];
	// 16 ints per text: 6 pose raw bits, x, y, color, bgColor, flags, scissor(5)
	private int[] textInts = new int[32 * 16];
	private int[] textCharOffset = new int[32];
	private int[] textCharLength = new int[32];
	private int textCharTotal;
	private int[] textCodePoints = new int[256];
	private Style[] textStyles = new Style[256];

	// Scratch sinks (zero-alloc text sequence capture & comparison)
	private final CaptureSink captureSink = new CaptureSink();
	private final MatchSink matchSink = new MatchSink();

	private final class CaptureSink implements FormattedCharSink {
		boolean overflow;
		@Override
		public boolean accept(int index, Style style, int codePoint) {
			if (style.isObfuscated() || textCharTotal >= MAX_TEXT_CHARS) {
				overflow = true;
				return false;
			}
			ensureTextCharCap(textCharTotal + 1);
			textCodePoints[textCharTotal] = codePoint;
			textStyles[textCharTotal] = style;
			textCharTotal++;
			return true;
		}
	}

	private final class MatchSink implements FormattedCharSink {
		int cursor;
		int end;
		boolean mismatch;
		@Override
		public boolean accept(int index, Style style, int codePoint) {
			if (style.isObfuscated() || cursor >= end
					|| textCodePoints[cursor] != codePoint
					|| !Objects.equals(textStyles[cursor], style)) {
				mismatch = true;
				return false;
			}
			cursor++;
			return true;
		}
	}

	/**
	 * Miss-rate back-off: once more than 24 of a 32-frame window miss (dynamic PvP HUDs, or screens
	 * that can never retain such as the inventory's player model), capture and matching pause for 2 s
	 * so those frames stop paying match + capture overhead. Every enabled frame records exactly one
	 * outcome: a hit, or a miss for a failed match, capture or post-prepare finish.
	 */
	public static final class Backoff {
		static final int WINDOW_FRAMES = 32;
		static final int MAX_WINDOW_MISSES = 24;
		static final long PAUSE_NS = 2_000_000_000L;

		private final LongSupplier clock;
		private int windowFrames;
		private int windowMisses;
		private long pauseUntilNs;
		private boolean paused;

		public Backoff() {
			this(System::nanoTime);
		}

		Backoff(LongSupplier clock) {
			this.clock = clock;
		}

		/** Returns {@code true} while paused; resets the window when the pause expires. */
		public boolean isPaused() {
			if (!paused) {
				return false;
			}
			if (clock.getAsLong() - pauseUntilNs < 0L) {
				return true;
			}
			paused = false;
			windowFrames = 0;
			windowMisses = 0;
			return false;
		}

		public void recordHit() {
			if (++windowFrames >= WINDOW_FRAMES) {
				windowFrames = 0;
				windowMisses = 0;
			}
		}

		/** Records a miss; returns {@code true} if this miss started a pause. */
		public boolean recordMiss() {
			windowMisses++;
			if (++windowFrames < WINDOW_FRAMES) {
				return false;
			}
			boolean pause = windowMisses > MAX_WINDOW_MISSES;
			if (pause) {
				pauseUntilNs = clock.getAsLong() + PAUSE_NS;
				paused = true;
			}
			windowFrames = 0;
			windowMisses = 0;
			return pause;
		}
	}

	public boolean isValid() {
		return valid;
	}

	public void beginSlotRecording() {
		recordedSlotCount = 0;
		slotOverflow = false;
		activeSlotRecorder = this;
	}

	public void endSlotRecording() {
		if (activeSlotRecorder == this) {
			activeSlotRecorder = null;
		}
	}

	private void recordAtlasSlot(GuiItemAtlas.SlotView sv) {
		if (sv == null || sv.textureView() == null || recordedSlotCount >= itemCount) {
			slotOverflow = true;
			return;
		}
		int idx = recordedSlotCount++;
		ensureItemCap(idx + 1);
		itemSlotView[idx] = sv.textureView();
		int off = idx << 2;
		itemSlotUvs[off] = Float.floatToRawIntBits(sv.u0());
		itemSlotUvs[off + 1] = Float.floatToRawIntBits(sv.v0());
		itemSlotUvs[off + 2] = Float.floatToRawIntBits(sv.u1());
		itemSlotUvs[off + 3] = Float.floatToRawIntBits(sv.v1());
	}

	public boolean finishCaptureAfterPrepare(GuiItemAtlas currentAtlas) {
		endSlotRecording();
		boolean wasCapturing = this.capturing;
		this.capturing = false;
		if (!wasCapturing || nodeCount <= 0 || slotOverflow || recordedSlotCount != itemCount
				|| GuiRetainedFrameInvalidator.epoch() != this.invalidatorEpoch) {
			invalidate();
			return false;
		}
		this.itemAtlas = currentAtlas;
		valid = true;
		return true;
	}

	public void invalidate() {
		endSlotRecording();
		valid = false;
		capturing = false;
		itemAtlas = null;
		if (elemCount > 0) {
			Arrays.fill(elemPipeline, 0, elemCount, null);
			Arrays.fill(elemTex0, 0, elemCount, null);
			Arrays.fill(elemTex1, 0, elemCount, null);
			Arrays.fill(elemTex2, 0, elemCount, null);
			Arrays.fill(elemSamp0, 0, elemCount, null);
			Arrays.fill(elemSamp1, 0, elemCount, null);
			Arrays.fill(elemSamp2, 0, elemCount, null);
			elemCount = 0;
		}
		if (itemCount > 0) {
			Arrays.fill(itemSlotView, 0, itemCount, null);
			itemCount = 0;
		}
		if (itemIdTotal > 0) {
			Arrays.fill(itemIdElements, 0, itemIdTotal, null);
			itemIdTotal = 0;
		}
		if (textCount > 0) {
			Arrays.fill(textFont, 0, textCount, null);
			Arrays.fill(textPrepared, 0, textCount, null);
			textCount = 0;
		}
		if (textCharTotal > 0) {
			Arrays.fill(textStyles, 0, textCharTotal, null);
			textCharTotal = 0;
		}
		nodeCount = 0;
		recordedSlotCount = 0;
	}

	/**
	 * Verifies that {@code renderState} matches the retained snapshot bit-for-bit, refreshes & validates
	 * every item atlas slot (keeping Aurora glint and Ephemera foil updates live), and confirms all
	 * GPU vertex/index buffers and retained draw textures remain open and current.
	 */
	public boolean matches(
		GuiRenderState renderState,
		GuiItemAtlas currentAtlas,
		List<?> retainedDraws,
		Object vertexBuffer,
		WindowRenderState win,
		GuiFeatures features
	) {
		if (!valid || retainedDraws.isEmpty()
				|| !(vertexBuffer instanceof StagedVertexBufferRetainAccess vb)
				|| !vb.ephemera$hasLiveUploadedBuffer()) {
			return false;
		}
		if (win.width != winWidth || win.height != winHeight || win.guiScale != guiScale
				|| currentAtlas != itemAtlas
				|| GuiRetainedFrameInvalidator.epoch() != invalidatorEpoch
				|| features.skipTextSortWork != skipTextSortWork
				|| features.fastLtrText != fastLtrText) {
			return false;
		}
		if (!(renderState instanceof GuiRenderStateAccess rsAccess)) {
			return false;
		}
		if (rsAccess.ephemera$firstStratumAfterBlur() != firstStratumAfterBlur) {
			return false;
		}
		List<?> strata = rsAccess.ephemera$strata();
		int nIdx = 0, eIdx = 0, iIdx = 0, tIdx = 0;
		for (int s = 0, sc = strata.size(); s < sc; s++) {
			Object nodeObj = strata.get(s);
			boolean stratumStart = true;
			while (nodeObj != null) {
				if (nIdx >= nodeCount || !(nodeObj instanceof GuiRenderStateNodeAccess node)) {
					return false;
				}
				List<PictureInPictureRenderState> pips = node.ephemera$picturesInPictureStates();
				if (pips != null && !pips.isEmpty()) {
					return false;
				}
				List<GuiElementRenderState> glyphs = node.ephemera$glyphStates();
				if (glyphs != null && !glyphs.isEmpty()) {
					return false;
				}
				List<GuiElementRenderState> elems = node.ephemera$elementStates();
				List<GuiItemRenderState> items = node.ephemera$itemStates();
				List<GuiTextRenderState> texts = node.ephemera$textStates();
				int ec = elems != null ? elems.size() : 0;
				int ic = items != null ? items.size() : 0;
				int tc = texts != null ? texts.size() : 0;
				int nOff = nIdx << 2;
				if (nodeShape[nOff] != (stratumStart ? 1 : 0)
						|| nodeShape[nOff + 1] != ec
						|| nodeShape[nOff + 2] != ic
						|| nodeShape[nOff + 3] != tc) {
					return false;
				}
				nIdx++;
				stratumStart = false;

				for (int j = 0; j < ec; j++) {
					if (eIdx >= elemCount || !matchElement(eIdx++, elems.get(j))) {
						return false;
					}
				}
				for (int j = 0; j < ic; j++) {
					if (iIdx >= itemCount || !matchItemHeader(iIdx++, items.get(j))) {
						return false;
					}
				}
				for (int j = 0; j < tc; j++) {
					if (tIdx >= textCount || !matchText(tIdx++, texts.get(j))) {
						return false;
					}
				}
				nodeObj = node.ephemera$up();
			}
		}
		if (nIdx != nodeCount || eIdx != elemCount || iIdx != itemCount || tIdx != textCount) {
			return false;
		}
		// Validate GPU texture liveness on every retained Draw before refreshing item slots.
		if (!drawsLive(retainedDraws, vertexBuffer)) {
			return false;
		}
		// Refresh and verify animated/foil item atlas SlotViews so Aurora glint (which leaves
		// isAnimated() == false on glint-only items) & Ephemera foil redraws stay live, while
		// purely static items verify open texture liveness without allocating SlotView or hashing
		// DynamicAtlasAllocator (any reclaim/invalidate bumps GuiRetainedFrameInvalidator.epoch()).
		if (itemCount > 0) {
			if (currentAtlas == null) {
				return false;
			}
			boolean skipStatic = canSkipStaticAtlasLookup();
			int slotIdx = 0;
			for (int s = 0, sc = strata.size(); s < sc; s++) {
				Object nodeObj = strata.get(s);
				while (nodeObj != null) {
					GuiRenderStateNodeAccess node = (GuiRenderStateNodeAccess) nodeObj;
					List<GuiItemRenderState> items = node.ephemera$itemStates();
					if (items != null) {
						for (int j = 0, ic = items.size(); j < ic; j++) {
							if (!itemNeedsRefresh[slotIdx] && skipStatic) {
								GpuTextureView view = itemSlotView[slotIdx];
								if (view == null || !isTextureOpen(view)) {
									return false;
								}
								slotIdx++;
								continue;
							}
							GuiItemAtlas.SlotView sv = currentAtlas.getOrUpdate(items.get(j).itemStackRenderState());
							if (sv == null || sv.textureView() == null
									|| sv.textureView() != itemSlotView[slotIdx]
									|| !isTextureOpen(sv.textureView())) {
								return false;
							}
							int off = slotIdx << 2;
							if (Float.floatToRawIntBits(sv.u0()) != itemSlotUvs[off]
									|| Float.floatToRawIntBits(sv.v0()) != itemSlotUvs[off + 1]
									|| Float.floatToRawIntBits(sv.u1()) != itemSlotUvs[off + 2]
									|| Float.floatToRawIntBits(sv.v1()) != itemSlotUvs[off + 3]) {
								return false;
							}
							slotIdx++;
						}
					}
					nodeObj = node.ephemera$up();
				}
			}
		}
		return true;
	}

	/**
	 * Deep-copies {@code renderState} into flat arrays BEFORE {@code GuiRenderer.prepare()} mutates it.
	 * Returns {@code true} if the frame is eligible for retention (caller then records item slots during
	 * {@code prepare()} and calls {@link #finishCaptureAfterPrepare()}).
	 */
	public boolean capture(
		GuiRenderState renderState,
		GuiItemAtlas currentAtlas,
		WindowRenderState win,
		GuiFeatures features
	) {
		// The caller normally flushes (and so invalidates) right before capturing; only reset if dirty.
		if (valid || capturing || nodeCount != 0 || elemCount != 0 || itemCount != 0 || textCount != 0
				|| itemIdTotal != 0 || textCharTotal != 0) {
			invalidate();
		}
		if (!(renderState instanceof GuiRenderStateAccess rsAccess) || !prescan(rsAccess.ephemera$strata())) {
			return false;
		}
		winWidth = win.width;
		winHeight = win.height;
		guiScale = win.guiScale;
		firstStratumAfterBlur = rsAccess.ephemera$firstStratumAfterBlur();
		skipTextSortWork = features.skipTextSortWork;
		fastLtrText = features.fastLtrText;
		itemAtlas = currentAtlas;
		invalidatorEpoch = GuiRetainedFrameInvalidator.epoch();

		List<?> strata = rsAccess.ephemera$strata();
		for (int s = 0, sc = strata.size(); s < sc; s++) {
			Object nodeObj = strata.get(s);
			boolean stratumStart = true;
			while (nodeObj != null) {
				// prescan() already verified node types, PiP/glyph absence and size limits.
				GuiRenderStateNodeAccess node = (GuiRenderStateNodeAccess) nodeObj;
				List<GuiElementRenderState> elems = node.ephemera$elementStates();
				List<GuiItemRenderState> items = node.ephemera$itemStates();
				List<GuiTextRenderState> texts = node.ephemera$textStates();
				int ec = elems != null ? elems.size() : 0;
				int ic = items != null ? items.size() : 0;
				int tc = texts != null ? texts.size() : 0;
				ensureNodeCap(nodeCount + 1);
				int nOff = nodeCount << 2;
				nodeShape[nOff] = stratumStart ? 1 : 0;
				nodeShape[nOff + 1] = ec;
				nodeShape[nOff + 2] = ic;
				nodeShape[nOff + 3] = tc;
				nodeCount++;
				stratumStart = false;

				for (int j = 0; j < ec; j++) {
					if (!captureElement(elems.get(j))) {
						invalidate();
						return false;
					}
				}
				for (int j = 0; j < ic; j++) {
					if (!captureItem(items.get(j))) {
						invalidate();
						return false;
					}
				}
				for (int j = 0; j < tc; j++) {
					if (!captureText(texts.get(j))) {
						invalidate();
						return false;
					}
				}
				nodeObj = node.ephemera$up();
			}
		}
		this.capturing = true;
		return true;
	}

	/**
	 * Read-only walk rejecting frames that can never be retained (picture-in-picture renderers such as
	 * the inventory player model, glyph states, unsupported element classes, oversized or untracked items,
	 * obfuscated text, size limits, empty frames) before {@link #capture} deep-copies anything.
	 * {@code ensurePrepared()} is memoized on the state and {@code prepare()} calls it anyway.
	 */
	private static boolean prescan(List<?> strata) {
		int elems = 0, items = 0, texts = 0;
		for (int s = 0, sc = strata.size(); s < sc; s++) {
			Object nodeObj = strata.get(s);
			while (nodeObj != null) {
				if (!(nodeObj instanceof GuiRenderStateNodeAccess node)) {
					return false;
				}
				List<PictureInPictureRenderState> pips = node.ephemera$picturesInPictureStates();
				if (pips != null && !pips.isEmpty()) {
					return false;
				}
				List<GuiElementRenderState> glyphs = node.ephemera$glyphStates();
				if (glyphs != null && !glyphs.isEmpty()) {
					return false;
				}
				List<GuiElementRenderState> elemList = node.ephemera$elementStates();
				List<GuiItemRenderState> itemList = node.ephemera$itemStates();
				List<GuiTextRenderState> textList = node.ephemera$textStates();
				int ec = elemList != null ? elemList.size() : 0;
				int ic = itemList != null ? itemList.size() : 0;
				int tc = textList != null ? textList.size() : 0;
				elems += ec;
				items += ic;
				texts += tc;
				if (elems > MAX_ELEMENTS || items > MAX_ITEMS || texts > MAX_TEXTS) {
					return false;
				}
				for (int j = 0; j < ec; j++) {
					GuiElementRenderState elem = elemList.get(j);
					Class<?> cls = elem != null ? elem.getClass() : null;
					if (cls != BlitRenderState.class && cls != ColoredRectangleRenderState.class
							&& cls != TiledBlitRenderState.class) {
						return false;
					}
				}
				for (int j = 0; j < ic; j++) {
					GuiItemRenderState item = itemList.get(j);
					if (item == null || item.oversizedItemBounds() != null) {
						return false;
					}
					var stackState = item.itemStackRenderState();
					if (stackState == null || stackState.isOversizedInGui()
							|| !(stackState instanceof TrackingItemStackRenderStateAccess)) {
						return false;
					}
				}
				for (int j = 0; j < tc; j++) {
					GuiTextRenderState text = textList.get(j);
					if (text == null || !((Object) text instanceof GuiTextRenderStateAccess)
							|| !(text.ensurePrepared() instanceof PreparedTextCacheable cacheable)
							|| !cacheable.ephemera$isCacheable()) {
						return false;
					}
				}
				nodeObj = node.ephemera$up();
			}
		}
		return elems != 0 || items != 0 || texts != 0;
	}

	private boolean captureElement(GuiElementRenderState elem) {
		if (elem == null) {
			return false;
		}
		Class<?> cls = elem.getClass();
		int idx = elemCount;
		ensureElemCap(idx + 1);
		int off = idx * 25;
		RenderPipeline pipeline;
		TextureSetup ts;
		Matrix3x2fc pose;
		ScreenRectangle scissor;
		ScreenRectangle bounds;
		byte kind;
		int tileW = 0, tileH = 0;
		if (cls == BlitRenderState.class) {
			BlitRenderState b = (BlitRenderState) elem;
			kind = KIND_BLIT;
			pipeline = b.pipeline();
			ts = b.textureSetup();
			pose = b.pose();
			elemInts[off + 6] = b.x0();
			elemInts[off + 7] = b.y0();
			elemInts[off + 8] = b.x1();
			elemInts[off + 9] = b.y1();
			elemInts[off + 10] = Float.floatToRawIntBits(b.u0());
			elemInts[off + 11] = Float.floatToRawIntBits(b.u1());
			elemInts[off + 12] = Float.floatToRawIntBits(b.v0());
			elemInts[off + 13] = Float.floatToRawIntBits(b.v1());
			elemInts[off + 14] = b.color();
			scissor = b.scissorArea();
			bounds = b.bounds();
		} else if (cls == ColoredRectangleRenderState.class) {
			ColoredRectangleRenderState r = (ColoredRectangleRenderState) elem;
			kind = KIND_COLOR_RECT;
			pipeline = r.pipeline();
			ts = r.textureSetup();
			pose = r.pose();
			elemInts[off + 6] = r.x0();
			elemInts[off + 7] = r.y0();
			elemInts[off + 8] = r.x1();
			elemInts[off + 9] = r.y1();
			elemInts[off + 10] = r.col1();
			elemInts[off + 11] = r.col2();
			elemInts[off + 12] = 0;
			elemInts[off + 13] = 0;
			elemInts[off + 14] = 0;
			scissor = r.scissorArea();
			bounds = r.bounds();
		} else if (cls == TiledBlitRenderState.class) {
			TiledBlitRenderState t = (TiledBlitRenderState) elem;
			kind = KIND_TILED_BLIT;
			pipeline = t.pipeline();
			ts = t.textureSetup();
			pose = t.pose();
			elemInts[off + 6] = t.x0();
			elemInts[off + 7] = t.y0();
			elemInts[off + 8] = t.x1();
			elemInts[off + 9] = t.y1();
			elemInts[off + 10] = Float.floatToRawIntBits(t.u0());
			elemInts[off + 11] = Float.floatToRawIntBits(t.u1());
			elemInts[off + 12] = Float.floatToRawIntBits(t.v0());
			elemInts[off + 13] = Float.floatToRawIntBits(t.v1());
			elemInts[off + 14] = t.color();
			tileW = t.tileWidth();
			tileH = t.tileHeight();
			scissor = t.scissorArea();
			bounds = t.bounds();
		} else {
			return false;
		}
		if (ts == null || pose == null) {
			return false;
		}
		elemKind[idx] = kind;
		elemPipeline[idx] = pipeline;
		elemTex0[idx] = ts.texure0();
		elemTex1[idx] = ts.texure1();
		elemTex2[idx] = ts.texure2();
		elemSamp0[idx] = ts.sampler0();
		elemSamp1[idx] = ts.sampler1();
		elemSamp2[idx] = ts.sampler2();
		writePose(elemInts, off, pose);
		writeRect(elemInts, off + 15, scissor);
		writeRect(elemInts, off + 20, bounds);
		if (kind == KIND_TILED_BLIT) {
			ensureElemTileCap(idx + 1);
			elemTileW[idx] = tileW;
			elemTileH[idx] = tileH;
		}
		elemCount++;
		return true;
	}

	private int[] elemTileW = new int[64];
	private int[] elemTileH = new int[64];

	private void ensureElemTileCap(int cap) {
		if (elemTileW.length < cap) {
			int n = Math.max(cap, elemTileW.length << 1);
			elemTileW = Arrays.copyOf(elemTileW, n);
			elemTileH = Arrays.copyOf(elemTileH, n);
		}
	}

	private boolean matchElement(int idx, GuiElementRenderState elem) {
		if (elem == null) {
			return false;
		}
		byte kind = elemKind[idx];
		int off = idx * 25;
		TextureSetup ts;
		Matrix3x2fc pose;
		ScreenRectangle scissor;
		ScreenRectangle bounds;
		if (kind == KIND_BLIT) {
			if (elem.getClass() != BlitRenderState.class) return false;
			BlitRenderState b = (BlitRenderState) elem;
			if (b.pipeline() != elemPipeline[idx]
					|| b.x0() != elemInts[off + 6] || b.y0() != elemInts[off + 7]
					|| b.x1() != elemInts[off + 8] || b.y1() != elemInts[off + 9]
					|| Float.floatToRawIntBits(b.u0()) != elemInts[off + 10]
					|| Float.floatToRawIntBits(b.u1()) != elemInts[off + 11]
					|| Float.floatToRawIntBits(b.v0()) != elemInts[off + 12]
					|| Float.floatToRawIntBits(b.v1()) != elemInts[off + 13]
					|| b.color() != elemInts[off + 14]) {
				return false;
			}
			ts = b.textureSetup();
			pose = b.pose();
			scissor = b.scissorArea();
			bounds = b.bounds();
		} else if (kind == KIND_COLOR_RECT) {
			if (elem.getClass() != ColoredRectangleRenderState.class) return false;
			ColoredRectangleRenderState r = (ColoredRectangleRenderState) elem;
			if (r.pipeline() != elemPipeline[idx]
					|| r.x0() != elemInts[off + 6] || r.y0() != elemInts[off + 7]
					|| r.x1() != elemInts[off + 8] || r.y1() != elemInts[off + 9]
					|| r.col1() != elemInts[off + 10] || r.col2() != elemInts[off + 11]) {
				return false;
			}
			ts = r.textureSetup();
			pose = r.pose();
			scissor = r.scissorArea();
			bounds = r.bounds();
		} else {
			if (elem.getClass() != TiledBlitRenderState.class) return false;
			TiledBlitRenderState t = (TiledBlitRenderState) elem;
			if (t.pipeline() != elemPipeline[idx]
					|| t.x0() != elemInts[off + 6] || t.y0() != elemInts[off + 7]
					|| t.x1() != elemInts[off + 8] || t.y1() != elemInts[off + 9]
					|| Float.floatToRawIntBits(t.u0()) != elemInts[off + 10]
					|| Float.floatToRawIntBits(t.u1()) != elemInts[off + 11]
					|| Float.floatToRawIntBits(t.v0()) != elemInts[off + 12]
					|| Float.floatToRawIntBits(t.v1()) != elemInts[off + 13]
					|| t.color() != elemInts[off + 14]
					|| t.tileWidth() != elemTileW[idx]
					|| t.tileHeight() != elemTileH[idx]) {
				return false;
			}
			ts = t.textureSetup();
			pose = t.pose();
			scissor = t.scissorArea();
			bounds = t.bounds();
		}
		if (ts == null || pose == null
				|| ts.texure0() != elemTex0[idx] || ts.texure1() != elemTex1[idx] || ts.texure2() != elemTex2[idx]
				|| ts.sampler0() != elemSamp0[idx] || ts.sampler1() != elemSamp1[idx] || ts.sampler2() != elemSamp2[idx]) {
			return false;
		}
		return matchPose(elemInts, off, pose)
			&& matchRect(elemInts, off + 15, scissor)
			&& matchRect(elemInts, off + 20, bounds);
	}

	private boolean captureItem(GuiItemRenderState item) {
		if (item == null || item.oversizedItemBounds() != null) {
			return false;
		}
		var stackState = item.itemStackRenderState();
		if (stackState == null || stackState.isOversizedInGui()
				|| !(stackState instanceof TrackingItemStackRenderStateAccess access)) {
			return false;
		}
		List<Object> idElems = access.ephemera$modelIdentityElements();
		if (idElems == null || idElems.isEmpty()) {
			return false;
		}
		int idx = itemCount;
		ensureItemCap(idx + 1);
		itemNeedsRefresh[idx] = stackState.isAnimated() || GuiItemBakingManager.hasFoil(stackState);
		int off = idx * 18;
		writePose(itemInts, off, item.pose());
		itemInts[off + 6] = item.x();
		itemInts[off + 7] = item.y();
		writeRect(itemInts, off + 8, item.scissorArea());
		writeRect(itemInts, off + 13, item.bounds());
		int len = idElems.size();
		itemIdOffset[idx] = itemIdTotal;
		itemIdLength[idx] = len;
		ensureItemIdCap(itemIdTotal + len);
		for (int i = 0; i < len; i++) {
			itemIdElements[itemIdTotal++] = idElems.get(i);
		}
		itemCount++;
		return true;
	}

	private boolean matchItemHeader(int idx, GuiItemRenderState item) {
		if (item == null || item.oversizedItemBounds() != null) {
			return false;
		}
		var stackState = item.itemStackRenderState();
		if (stackState == null || stackState.isOversizedInGui()
				|| !(stackState instanceof TrackingItemStackRenderStateAccess access)) {
			return false;
		}
		if ((stackState.isAnimated() || GuiItemBakingManager.hasFoil(stackState)) != itemNeedsRefresh[idx]) {
			return false;
		}
		int off = idx * 18;
		if (item.x() != itemInts[off + 6] || item.y() != itemInts[off + 7]
				|| !matchPose(itemInts, off, item.pose())
				|| !matchRect(itemInts, off + 8, item.scissorArea())
				|| !matchRect(itemInts, off + 13, item.bounds())) {
			return false;
		}
		List<Object> idElems = access.ephemera$modelIdentityElements();
		int len = itemIdLength[idx];
		if (idElems == null || idElems.size() != len) {
			return false;
		}
		int start = itemIdOffset[idx];
		for (int i = 0; i < len; i++) {
			if (!Objects.equals(itemIdElements[start + i], idElems.get(i))) {
				return false;
			}
		}
		return true;
	}

	private boolean captureText(GuiTextRenderState state) {
		if (state == null || !((Object) state instanceof GuiTextRenderStateAccess access)) {
			return false;
		}
		Font.PreparedText prepared = state.ensurePrepared();
		if (!(prepared instanceof PreparedTextCacheable cacheable) || !cacheable.ephemera$isCacheable()) {
			return false;
		}
		int start = textCharTotal;
		captureSink.overflow = false;
		FormattedCharSequence seq = access.ephemera$text();
		if (seq == null || !seq.accept(captureSink) || captureSink.overflow) {
			return false;
		}
		int idx = textCount;
		ensureTextCap(idx + 1);
		textFont[idx] = access.ephemera$font();
		textPrepared[idx] = prepared;
		int off = idx * 16;
		writePose(textInts, off, state.pose);
		textInts[off + 6] = access.ephemera$x();
		textInts[off + 7] = access.ephemera$y();
		textInts[off + 8] = access.ephemera$color();
		textInts[off + 9] = access.ephemera$backgroundColor();
		textInts[off + 10] = (access.ephemera$dropShadow() ? 1 : 0) | (access.ephemera$includeEmpty() ? 2 : 0);
		writeRect(textInts, off + 11, state.scissor);
		textCharOffset[idx] = start;
		textCharLength[idx] = textCharTotal - start;
		textCount++;
		return true;
	}

	private boolean matchText(int idx, GuiTextRenderState state) {
		if (state == null || !((Object) state instanceof GuiTextRenderStateAccess access)) {
			return false;
		}
		if (access.ephemera$font() != textFont[idx]) {
			return false;
		}
		int off = idx * 16;
		int flags = (access.ephemera$dropShadow() ? 1 : 0) | (access.ephemera$includeEmpty() ? 2 : 0);
		if (access.ephemera$x() != textInts[off + 6]
				|| access.ephemera$y() != textInts[off + 7]
				|| access.ephemera$color() != textInts[off + 8]
				|| access.ephemera$backgroundColor() != textInts[off + 9]
				|| flags != textInts[off + 10]
				|| !matchPose(textInts, off, state.pose)
				|| !matchRect(textInts, off + 11, state.scissor)) {
			return false;
		}
		Font.PreparedText prepared = state.ensurePrepared();
		if (!(prepared instanceof PreparedTextCacheable cacheable) || !cacheable.ephemera$isCacheable()) {
			return false;
		}
		// O(1) fast-accept when WorldPreparedTextCache returned the exact same immutable PreparedText instance.
		if (prepared == textPrepared[idx]) {
			return true;
		}
		int start = textCharOffset[idx];
		int len = textCharLength[idx];
		matchSink.cursor = start;
		matchSink.end = start + len;
		matchSink.mismatch = false;
		FormattedCharSequence seq = access.ephemera$text();
		return seq != null && seq.accept(matchSink) && !matchSink.mismatch && matchSink.cursor == matchSink.end;
	}

	/** Whether kept draws can be submitted again: live vertices, and no texture closed since. */
	public static boolean drawsLive(List<?> draws, Object vertexBuffer) {
		if (draws.isEmpty() || !(vertexBuffer instanceof StagedVertexBufferRetainAccess vb)
				|| !vb.ephemera$hasLiveUploadedBuffer()) {
			return false;
		}
		GpuTextureView currentLightmap = Minecraft.getInstance().gameRenderer.lightmap();
		for (int d = 0, dc = draws.size(); d < dc; d++) {
			Object drawObj = draws.get(d);
			if (!(drawObj instanceof StagedVertexBufferRetainAccess.DrawAccess da)) {
				return false;
			}
			TextureSetup ts = da.ephemera$textureSetup();
			if (ts != null) {
				if (!isTextureOpen(ts.texure0()) || !isTextureOpen(ts.texure1())) {
					return false;
				}
				GpuTextureView t2 = ts.texure2();
				if (t2 != null && (t2 != currentLightmap || !isTextureOpen(t2))) {
					return false;
				}
			}
		}
		return true;
	}

	private static boolean isTextureOpen(GpuTextureView view) {
		return view == null || (!view.isClosed() && !view.texture().isClosed());
	}

	private static void writePose(int[] dst, int off, Matrix3x2fc m) {
		dst[off] = Float.floatToRawIntBits(m.m00());
		dst[off + 1] = Float.floatToRawIntBits(m.m01());
		dst[off + 2] = Float.floatToRawIntBits(m.m10());
		dst[off + 3] = Float.floatToRawIntBits(m.m11());
		dst[off + 4] = Float.floatToRawIntBits(m.m20());
		dst[off + 5] = Float.floatToRawIntBits(m.m21());
	}

	private static boolean matchPose(int[] src, int off, Matrix3x2fc m) {
		return Float.floatToRawIntBits(m.m00()) == src[off]
			&& Float.floatToRawIntBits(m.m01()) == src[off + 1]
			&& Float.floatToRawIntBits(m.m10()) == src[off + 2]
			&& Float.floatToRawIntBits(m.m11()) == src[off + 3]
			&& Float.floatToRawIntBits(m.m20()) == src[off + 4]
			&& Float.floatToRawIntBits(m.m21()) == src[off + 5];
	}

	private static void writeRect(int[] dst, int off, ScreenRectangle r) {
		if (r == null) {
			dst[off] = 0;
		} else {
			dst[off] = 1;
			dst[off + 1] = r.left();
			dst[off + 2] = r.top();
			dst[off + 3] = r.width();
			dst[off + 4] = r.height();
		}
	}

	private static boolean matchRect(int[] src, int off, ScreenRectangle r) {
		if (r == null) {
			return src[off] == 0;
		}
		return src[off] == 1
			&& r.left() == src[off + 1]
			&& r.top() == src[off + 2]
			&& r.width() == src[off + 3]
			&& r.height() == src[off + 4];
	}

	private void ensureNodeCap(int cap) {
		int need = cap << 2;
		if (nodeShape.length < need) {
			nodeShape = Arrays.copyOf(nodeShape, Math.max(need, nodeShape.length << 1));
		}
	}

	private void ensureElemCap(int cap) {
		if (elemKind.length < cap) {
			int n = Math.max(cap, elemKind.length << 1);
			elemKind = Arrays.copyOf(elemKind, n);
			elemPipeline = Arrays.copyOf(elemPipeline, n);
			elemTex0 = Arrays.copyOf(elemTex0, n);
			elemTex1 = Arrays.copyOf(elemTex1, n);
			elemTex2 = Arrays.copyOf(elemTex2, n);
			elemSamp0 = Arrays.copyOf(elemSamp0, n);
			elemSamp1 = Arrays.copyOf(elemSamp1, n);
			elemSamp2 = Arrays.copyOf(elemSamp2, n);
			elemInts = Arrays.copyOf(elemInts, n * 25);
			ensureElemTileCap(n);
		}
	}

	private void ensureItemCap(int cap) {
		if (itemIdOffset.length < cap) {
			int n = Math.max(cap, itemIdOffset.length << 1);
			itemIdOffset = Arrays.copyOf(itemIdOffset, n);
			itemIdLength = Arrays.copyOf(itemIdLength, n);
			itemInts = Arrays.copyOf(itemInts, n * 18);
			itemNeedsRefresh = Arrays.copyOf(itemNeedsRefresh, n);
			itemSlotView = Arrays.copyOf(itemSlotView, n);
			itemSlotUvs = Arrays.copyOf(itemSlotUvs, n * 4);
		}
	}

	private void ensureItemIdCap(int cap) {
		if (itemIdElements.length < cap) {
			itemIdElements = Arrays.copyOf(itemIdElements, Math.max(cap, itemIdElements.length << 1));
		}
	}

	private void ensureTextCap(int cap) {
		if (textFont.length < cap) {
			int n = Math.max(cap, textFont.length << 1);
			textFont = Arrays.copyOf(textFont, n);
			textPrepared = Arrays.copyOf(textPrepared, n);
			textInts = Arrays.copyOf(textInts, n * 16);
			textCharOffset = Arrays.copyOf(textCharOffset, n);
			textCharLength = Arrays.copyOf(textCharLength, n);
		}
	}

	private void ensureTextCharCap(int cap) {
		if (textCodePoints.length < cap) {
			int n = Math.max(cap, textCodePoints.length << 1);
			textCodePoints = Arrays.copyOf(textCodePoints, n);
			textStyles = Arrays.copyOf(textStyles, n);
		}
	}
}
