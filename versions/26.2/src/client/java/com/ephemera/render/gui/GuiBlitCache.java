package com.ephemera.render.gui;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.Arrays;
import java.util.Objects;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.TiledBlitRenderState;
import org.joml.Matrix3x2f;

/**
 * Render-thread 2-way set-associative cache for recurring HUD/GUI {@link BlitRenderState} and
 * {@link TiledBlitRenderState} records (e.g., hotbar icons, hearts, armor bars, 9-sliced panels,
 * Creative tab buttons, and Aurora HUD sprites).
 *
 * <p>Every slot carries a last-used frame epoch and stale slots are swept incrementally on
 * {@link #onFrameStart()} so closed dynamic {@link GpuTextureView}s (such as resized blur targets
 * or closed screens) are released within a few frames and never retained across world/screen
 * transitions. Eviction never mutates an already-submitted immutable record.
 */
public final class GuiBlitCache {
	private static final int BLIT_SET_BITS = 9; // 512 sets * 2 ways = 1024 entries
	private static final int BLIT_SLOTS = 2 << BLIT_SET_BITS;
	private static final int TILED_SET_BITS = 6; // 64 sets * 2 ways = 128 entries
	private static final int TILED_SLOTS = 2 << TILED_SET_BITS;
	private static final int STALE_FRAMES = 8;
	private static final int SWEEP_STRIDE = 64;

	private static final GuiBlitCache INSTANCE = new GuiBlitCache();

	private final BlitRenderState[] blits = new BlitRenderState[BLIT_SLOTS];
	private final int[] blitEpochs = new int[BLIT_SLOTS];
	private final TiledBlitRenderState[] tiled = new TiledBlitRenderState[TILED_SLOTS];
	private final int[] tiledEpochs = new int[TILED_SLOTS];
	private int frameEpoch = 1;
	private int sweepCursor;

	GuiBlitCache() {}

	public static GuiBlitCache renderThreadInstance() {
		return INSTANCE;
	}

	/** Advances the frame epoch and sweeps a slice of stale slots so dead texture views are promptly freed. */
	public static void onFrameStart() {
		INSTANCE.advanceFrame();
	}

	public static void clearAll() {
		INSTANCE.clear();
	}

	void advanceFrame() {
		int now = ++frameEpoch;
		int start = sweepCursor;
		int end = start + SWEEP_STRIDE;
		for (int i = start; i < end; i++) {
			BlitRenderState entry = blits[i];
			if (entry != null && (now - blitEpochs[i]) > STALE_FRAMES) {
				blits[i] = null;
				blitEpochs[i] = 0;
			}
		}
		int tiledStart = (start >>> 3) & (TILED_SLOTS - 1);
		int tiledEnd = Math.min(TILED_SLOTS, tiledStart + (SWEEP_STRIDE >>> 3));
		for (int i = tiledStart; i < tiledEnd; i++) {
			TiledBlitRenderState entry = tiled[i];
			if (entry != null && (now - tiledEpochs[i]) > STALE_FRAMES) {
				tiled[i] = null;
				tiledEpochs[i] = 0;
			}
		}
		sweepCursor = end >= BLIT_SLOTS ? 0 : end;
	}

	void clear() {
		Arrays.fill(blits, null);
		Arrays.fill(blitEpochs, 0);
		Arrays.fill(tiled, null);
		Arrays.fill(tiledEpochs, 0);
		sweepCursor = 0;
	}

	private static boolean texturesOpen(TextureSetup ts) {
		if (ts == null) return false;
		GpuTextureView t0 = ts.texure0();
		if (t0 != null && t0.isClosed()) return false;
		GpuTextureView t1 = ts.texure1();
		if (t1 != null && t1.isClosed()) return false;
		GpuTextureView t2 = ts.texure2();
		return t2 == null || !t2.isClosed();
	}

	// Keep Object pipeline parameter so shared src/client mixins can use @Coerce across 26.2 and 26.3.
	public static BlitRenderState createBlit(
		GuiBlitCache cache,
		Object pipeline,
		TextureSetup texture,
		Matrix3x2f pose,
		int x0, int y0, int x1, int y1,
		float u0, float u1, float v0, float v1,
		int color,
		ScreenRectangle clip
	) {
		if (cache == null || texture == null) {
			return new BlitRenderState((RenderPipeline) pipeline, texture, pose, x0, y0, x1, y1, u0, u1, v0, v1, color, clip);
		}
		int u0b = Float.floatToRawIntBits(u0);
		int u1b = Float.floatToRawIntBits(u1);
		int v0b = Float.floatToRawIntBits(v0);
		int v1b = Float.floatToRawIntBits(v1);
		int hash = (((((x0 * 31 + y0) * 31 + x1) * 31 + y1) * 31 + u0b) * 31 + v0b) * 31 + color
			^ System.identityHashCode(texture) ^ System.identityHashCode(pose);
		int slot = ((hash ^ (hash >>> 16)) * 0x9E3779B9) >>> (32 - BLIT_SET_BITS) << 1;
		int now = cache.frameEpoch;
		for (int i = slot; i <= slot + 1; i++) {
			BlitRenderState hit = cache.blits[i];
			if (hit != null
				&& hit.pipeline() == pipeline
				&& hit.textureSetup() == texture
				&& hit.pose() == pose
				&& Objects.equals(hit.scissorArea(), clip)
				&& hit.x0() == x0 && hit.y0() == y0 && hit.x1() == x1 && hit.y1() == y1
				&& Float.floatToRawIntBits(hit.u0()) == u0b
				&& Float.floatToRawIntBits(hit.u1()) == u1b
				&& Float.floatToRawIntBits(hit.v0()) == v0b
				&& Float.floatToRawIntBits(hit.v1()) == v1b
				&& hit.color() == color) {
				cache.blitEpochs[i] = now;
				return hit;
			}
		}
		BlitRenderState created = new BlitRenderState(
			(RenderPipeline) pipeline, texture, pose, x0, y0, x1, y1, u0, u1, v0, v1, color, clip);
		if (texturesOpen(texture)) {
			cache.blits[slot + 1] = cache.blits[slot];
			cache.blitEpochs[slot + 1] = cache.blitEpochs[slot];
			cache.blits[slot] = created;
			cache.blitEpochs[slot] = now;
		}
		return created;
	}

	public static TiledBlitRenderState createTiledBlit(
		GuiBlitCache cache,
		Object pipeline,
		TextureSetup texture,
		Matrix3x2f pose,
		int tileWidth, int tileHeight,
		int x0, int y0, int x1, int y1,
		float u0, float u1, float v0, float v1,
		int color,
		ScreenRectangle clip
	) {
		if (cache == null || texture == null) {
			return new TiledBlitRenderState(
				(RenderPipeline) pipeline, texture, pose, tileWidth, tileHeight,
				x0, y0, x1, y1, u0, u1, v0, v1, color, clip);
		}
		int u0b = Float.floatToRawIntBits(u0);
		int u1b = Float.floatToRawIntBits(u1);
		int v0b = Float.floatToRawIntBits(v0);
		int v1b = Float.floatToRawIntBits(v1);
		int hash = (((((x0 * 31 + y0) * 31 + x1) * 31 + y1) * 31 + tileWidth) * 31 + tileHeight) * 31 + color
			^ u0b ^ v0b ^ System.identityHashCode(texture) ^ System.identityHashCode(pose);
		int slot = ((hash ^ (hash >>> 16)) * 0x9E3779B9) >>> (32 - TILED_SET_BITS) << 1;
		int now = cache.frameEpoch;
		for (int i = slot; i <= slot + 1; i++) {
			TiledBlitRenderState hit = cache.tiled[i];
			if (hit != null
				&& hit.pipeline() == pipeline
				&& hit.textureSetup() == texture
				&& hit.pose() == pose
				&& Objects.equals(hit.scissorArea(), clip)
				&& hit.tileWidth() == tileWidth && hit.tileHeight() == tileHeight
				&& hit.x0() == x0 && hit.y0() == y0 && hit.x1() == x1 && hit.y1() == y1
				&& Float.floatToRawIntBits(hit.u0()) == u0b
				&& Float.floatToRawIntBits(hit.u1()) == u1b
				&& Float.floatToRawIntBits(hit.v0()) == v0b
				&& Float.floatToRawIntBits(hit.v1()) == v1b
				&& hit.color() == color) {
				cache.tiledEpochs[i] = now;
				return hit;
			}
		}
		TiledBlitRenderState created = new TiledBlitRenderState(
			(RenderPipeline) pipeline, texture, pose, tileWidth, tileHeight,
			x0, y0, x1, y1, u0, u1, v0, v1, color, clip);
		if (texturesOpen(texture)) {
			cache.tiled[slot + 1] = cache.tiled[slot];
			cache.tiledEpochs[slot + 1] = cache.tiledEpochs[slot];
			cache.tiled[slot] = created;
			cache.tiledEpochs[slot] = now;
		}
		return created;
	}
}
