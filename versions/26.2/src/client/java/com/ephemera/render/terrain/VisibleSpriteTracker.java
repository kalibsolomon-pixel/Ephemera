package com.ephemera.render.terrain;

import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;

import java.util.Arrays;
import java.util.List;

/**
 * Visible-only animated texture updates for the block atlas.
 *
 * <p>Each animated block-atlas sprite gets a dense id when the atlas uploads. The section
 * compiler records which ids a section's block models reference; every frame the chunk
 * batcher stamps the ids of the sections it actually draws, and the item, block-model and
 * moving-block feature renderers stamp the sprites of every quad they emit. An animation state then
 * skips its GPU blit while its sprite is unstamped, and redraws once it becomes visible.
 *
 * <p>A sprite drawn by none of those paths (for example one no loaded section uses) is not
 * animated, so its next stamp can show a frame up to one animation tick stale. A sprite is
 * always animated when:
 * <ul>
 *   <li>it belongs to a fluid model,</li>
 *   <li>a visible section contains a non-vanilla model whose sprites are unknown,</li>
 *   <li>the batcher has not run recently (so nothing is stamping), or</li>
 *   <li>the feature is disabled.</li>
 * </ul>
 * Stamps are wall-clock milliseconds compared against a short grace window, so a sprite is
 * at most one animation tick stale when it scrolls back into view.
 */
public final class VisibleSpriteTracker {
	/** How long a stamp keeps a sprite animating. */
	private static final long GRACE_MS = 200L;
	/** If the batcher has not stamped for this long, animate everything. */
	private static final long INACTIVE_MS = 250L;
	private static final long NEVER = Long.MIN_VALUE / 4;

	/** Per-atlas-upload state; replaced atomically so compile threads see a consistent set. */
	static final class Generation {
		final int id;
		final int count;
		final boolean[] neverSkip;
		final long[] lastVisible;
		final long[] lastExternal;
		volatile boolean fluidsScanned;

		Generation(int id, int count) {
			this.id = id;
			this.count = count;
			this.neverSkip = new boolean[count];
			this.lastVisible = new long[count];
			this.lastExternal = new long[count];
			Arrays.fill(lastVisible, NEVER);
			Arrays.fill(lastExternal, NEVER);
		}
	}

	private static volatile Generation current = new Generation(0, 0);
	private static int nextGenerationId = 1;

	// Render-thread state.
	private static volatile Thread renderThread;
	private static long lastBatchMillis = NEVER;
	private static int tickSerial = 1;

	/** Independent of wall-clock granularity. A reload also invalidates all mesh stamps. */
	public static long atlasTick() {
		return ((long) current.id << 32) | (tickSerial & 0xffff_ffffL);
	}
	private static long lastUntrackedVisibleMillis = NEVER;
	private static long tickNowMillis = NEVER;
	private static boolean trackingFrame;
	private static final int EXT_CACHE_SIZE = 64;
	private static final int EXT_CACHE_SHIFT = 26;
	private static int extCacheGenId = -1;
	private static final TextureAtlasSprite[] extCacheSprites = new TextureAtlasSprite[EXT_CACHE_SIZE];
	private static final int[] extCacheIds = new int[EXT_CACHE_SIZE];
	private static final long[] extCacheStampedTick = new long[EXT_CACHE_SIZE];

	private VisibleSpriteTracker() {}

	static Generation generation() {
		return current;
	}

	/** Called on the render thread after the block atlas uploaded its sprites. */
	public static void onBlockAtlasUpload(List<TextureAtlasSprite> sprites) {
		int count = 0;
		for (TextureAtlasSprite sprite : sprites) {
			SpriteContents contents = sprite.contents();
			if (contents instanceof AnimatedSpriteHandle handle) {
				handle.ephemera$setAnimId(contents.isAnimated() ? count++ : -1);
			}
		}
		Generation g = new Generation(nextGenerationId++, count);
		for (TextureAtlasSprite sprite : sprites) {
			SpriteContents contents = sprite.contents();
			if (contents instanceof AnimatedSpriteHandle handle) {
				int id = handle.ephemera$animId();
				if (id >= 0 && id < count) {
					Identifier name = contents.name();
					// Non-vanilla or non-block sprites on the block atlas, plus burning-entity flames
					// (rendered on entities without any fire block in terrain), stay conservatively active.
					if (!"minecraft".equals(name.getNamespace())
						|| !name.getPath().startsWith("block/")
						|| "block/fire_0".equals(name.getPath())
						|| "block/fire_1".equals(name.getPath())) {
						g.neverSkip[id] = true;
					}
				}
			}
		}
		current = g;
		if (Thread.currentThread() == renderThread) {
			extCacheGenId = -1;
			Arrays.fill(extCacheSprites, null);
		}
	}

	/** Caches wall-clock millis once per atlas tick so per-sprite/per-mip checks avoid JNI glfwGetTime. */
	public static void beginAtlasTick() {
		tickSerial++;
		tickNowMillis = Util.getMillis();
	}

	/** Called when the block atlas drops its texture data; every id becomes unknown. */
	public static void onBlockAtlasCleared() {
		current = new Generation(nextGenerationId++, 0);
		if (Thread.currentThread() == renderThread) {
			extCacheGenId = -1;
			Arrays.fill(extCacheSprites, null);
		}
	}

	public static void stampExternalId(int id, int generation) {
		Generation g = current;
		if (generation == g.id && id >= 0 && id < g.count) g.lastExternal[id] = lastBatchMillis;
	}

	public static int idOf(TextureAtlasSprite sprite) {
		return sprite.contents() instanceof AnimatedSpriteHandle handle ? handle.ephemera$animId() : -1;
	}

	/** Batcher frame start: arms tracking for this frame when the feature is enabled. */
	static void beginFrame(long now) {
		renderThread = Thread.currentThread();
		trackingFrame = TerrainFeatures.animateOnlyVisible();
		if (trackingFrame) {
			lastBatchMillis = now;
		}
	}

	public static boolean trackingFrame() {
		return trackingFrame;
	}

	/** Hoistable render-thread gate so hot quad loops avoid per-quad Thread.currentThread() checks. */
	public static boolean trackingOnRenderThread() {
		return trackingFrame && Thread.currentThread() == renderThread;
	}

	/** Stamps the sprites of a section that is drawn this frame. */
	static void markSection(SectionMeshRenderCache cache, long now) {
		Generation g = current;
		if (cache.ephemera$untrackedSprites() || cache.ephemera$spriteGeneration() != g.id) {
			lastUntrackedVisibleMillis = now;
			return;
		}
		int[] ids = cache.ephemera$animatedSprites();
		long[] visible = g.lastVisible;
		for (int id : ids) {
			if (id < visible.length) {
				visible[id] = now;
			}
		}
	}

	/** Stamps the sprite of a quad emitted by a feature renderer (items, block models, moving blocks). */
	public static void markExternal(BakedQuad quad) {
		if (Thread.currentThread() != renderThread) {
			return;
		}
		markExternalSpriteRenderThread(quad.materialInfo().sprite());
	}

	/** Fast render-thread-only external sprite stamp using a 64-entry identity cache. */
	public static void markExternalSpriteRenderThread(TextureAtlasSprite sprite) {
		if (sprite == null) {
			return;
		}
		Generation g = current;
		int gid = g.id;
		if (extCacheGenId != gid) {
			extCacheGenId = gid;
			Arrays.fill(extCacheSprites, null);
		}
		int slot = (System.identityHashCode(sprite) * 0x9E3779B9) >>> EXT_CACHE_SHIFT;
		int id;
		if (extCacheSprites[slot] == sprite) {
			id = extCacheIds[slot];
			if (id < 0 || extCacheStampedTick[slot] == tickSerial) {
				return;
			}
		} else {
			id = idOf(sprite);
			extCacheSprites[slot] = sprite;
			extCacheIds[slot] = id;
			if (id < 0) {
				extCacheStampedTick[slot] = NEVER;
				return;
			}
		}
		if (id < g.count) {
			long stamp = lastBatchMillis;
			g.lastExternal[id] = stamp;
			extCacheStampedTick[slot] = tickSerial;
		}
	}

	/** Decides whether an animation state for sprite {@code id} should upload this tick. */
	public static boolean shouldAnimate(int id) {
		if (id < 0 || !TerrainFeatures.animateOnlyVisible()) {
			return true;
		}
		Generation g = current;
		if (!g.fluidsScanned || id >= g.count || g.neverSkip[id]) {
			return true;
		}
		long now = tickNowMillis;
		if (now == NEVER) {
			now = Util.getMillis();
		}
		if (now - lastBatchMillis > INACTIVE_MS || now - lastUntrackedVisibleMillis < GRACE_MS) {
			return true;
		}
		return now - g.lastVisible[id] < GRACE_MS || now - g.lastExternal[id] < GRACE_MS;
	}
}
