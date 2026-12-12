package com.ephemera.render.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import java.lang.reflect.Field;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import org.joml.Matrix3x2f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Verifies the Wave 21 2-way set-associative {@link GuiBoundsCache}: colliding rectangles that
 * map to the same set coexist without conflict-eviction thrash, off-thread calls allocate safely,
 * and transformed/scissored bounds match vanilla geometry.
 */
final class Wave21GuiBoundsCacheTest {
	private static final Field RENDER_THREAD_FIELD;

	static {
		try {
			RENDER_THREAD_FIELD = RenderSystem.class.getDeclaredField("renderThread");
			RENDER_THREAD_FIELD.setAccessible(true);
		} catch (ReflectiveOperationException failure) {
			throw new ExceptionInInitializerError(failure);
		}
	}

	private Thread previousRenderThread;

	@BeforeEach
	void setRenderThread() throws Exception {
		previousRenderThread = (Thread) RENDER_THREAD_FIELD.get(null);
		RENDER_THREAD_FIELD.set(null, Thread.currentThread());
	}

	@AfterEach
	void restoreRenderThread() throws Exception {
		RENDER_THREAD_FIELD.set(null, previousRenderThread);
	}

	private static int setFor(int x, int y, int w, int h) {
		long key = ((long) (x + 32768) << 48) | ((long) (y + 32768) << 32) | ((long) w << 16) | (long) h;
		int mix = (int) (key ^ (key >>> 32));
		return ((mix ^ (mix >>> 16)) * 0x9E3779B9) >>> (32 - 9);
	}

	@Test
	void twoWaySetAssociativityHoldsCollidingRectanglesWithoutThrash() {
		int targetSet = setFor(10, 20, 16, 16);
		int x2 = -1;
		for (int cand = 11; cand < 10_000; cand++) {
			if (setFor(cand, 20, 16, 16) == targetSet) {
				x2 = cand;
				break;
			}
		}
		assertEquals(targetSet, setFor(x2, 20, 16, 16), "expected a colliding x coordinate");

		ScreenRectangle a = GuiBoundsCache.get(10, 20, 16, 16);
		ScreenRectangle b = GuiBoundsCache.get(x2, 20, 16, 16);
		assertNotSame(a, b);
		assertSame(a, GuiBoundsCache.get(10, 20, 16, 16), "first entry must survive a same-set peer");
		assertSame(b, GuiBoundsCache.get(x2, 20, 16, 16), "second entry must survive a same-set peer");
		assertSame(a, GuiBoundsCache.get(10, 20, 16, 16), "alternating accesses must never thrash");
		assertSame(b, GuiBoundsCache.get(x2, 20, 16, 16), "alternating accesses must never thrash");
	}

	@Test
	void emptyAndOffThreadRectanglesFollowContract() throws Exception {
		assertSame(ScreenRectangle.empty(), GuiBoundsCache.get(0, 0, 0, 0));

		ScreenRectangle onThread = GuiBoundsCache.get(32, 48, 24, 24);
		assertSame(onThread, GuiBoundsCache.get(32, 48, 24, 24));

		RENDER_THREAD_FIELD.set(null, new Thread("other"));
		ScreenRectangle offThread = GuiBoundsCache.get(32, 48, 24, 24);
		assertNotSame(onThread, offThread, "off-thread callers must not touch render-thread arrays");
		assertEquals(onThread, offThread);
	}

	@Test
	void computeBoundsRespectsTranslationAndScissorClipping() {
		Matrix3x2f translated = new Matrix3x2f().translate(100.0f, 50.0f);
		ScreenRectangle scissor = new ScreenRectangle(104, 52, 12, 12);
		ScreenRectangle clipped = GuiBoundsCache.computeBounds(0, 0, 20, 20, translated, scissor);
		assertSame(scissor, clipped, "rect completely covering scissor returns the scissor instance");

		ScreenRectangle partial = GuiBoundsCache.computeBounds(0, 0, 10, 10, translated, scissor);
		assertEquals(new ScreenRectangle(104, 52, 6, 8), partial);

		assertNull(GuiBoundsCache.computeBounds(50, 50, 60, 60, translated, scissor),
			"disjoint rect must return null");
	}
}
