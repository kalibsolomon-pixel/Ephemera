package com.ephemera.mixin.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Field;
import org.joml.Matrix3x2fStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 6B {@link GuiGraphicsExtractorMixin} pose-stack reuse: the redirected
 * {@code new Matrix3x2fStack(16)} hands back one shared stack whose {@code clear()} reproduces a
 * fresh stack exactly (identity matrix, empty stack pointer), while foreign-mixin, off-thread, and
 * non-16 callers keep private allocations.
 */
final class Wave6AllocGuiStackTest {
	private GuiGraphicsExtractorMixin mixin;
	private Thread previousRenderThread;
	private int previousGate;

	@BeforeEach
	void createMixinAndAdoptRenderThread() throws Exception {
		mixin = new GuiGraphicsExtractorMixin() {};
		previousRenderThread = (Thread) field("ephemera$renderThread").get(null);
		previousGate = field("ephemera$stackGate").getInt(null);
		field("ephemera$renderThread").set(null, Thread.currentThread());
		field("ephemera$stackGate").setInt(null, 1); // pretend the foreign-mixin scan already passed
	}

	@AfterEach
	void restoreStaticState() throws Exception {
		field("ephemera$renderThread").set(null, previousRenderThread);
		field("ephemera$stackGate").setInt(null, previousGate);
	}

	private static Field field(String name) throws Exception {
		Field f = GuiGraphicsExtractorMixin.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private Matrix3x2fStack acquire(int stackSize) throws Exception {
		java.lang.reflect.Method handler = GuiGraphicsExtractorMixin.class
			.getDeclaredMethod("ephemera$reuseMatrixStack", int.class);
		handler.setAccessible(true);
		return (Matrix3x2fStack) handler.invoke(mixin, stackSize);
	}

	@Test
	void sharedStackIsReusedAndClearedPerExtraction() throws Exception {
		Matrix3x2fStack first = acquire(16);
		assertEquals(0, curr(first), "a fresh handout starts with an empty stack");
		assertEquals(1.0f, first.m00(), 0.0f);
		assertEquals(1.0f, first.m11(), 0.0f);
		assertEquals(0.0f, first.m20(), 0.0f);

		first.pushMatrix();
		first.translate(12.0f, -4.0f);
		assertEquals(1, curr(first), "extraction moved the stack pointer");

		Matrix3x2fStack second = acquire(16);
		assertSame(first, second, "the extractor stack must be lent across frames");
		assertEquals(0, curr(second), "every handout must reset the stack pointer");
		assertEquals(1.0f, second.m00(), 0.0f, "every handout must reset to the identity pose");
		assertEquals(0.0f, second.m20(), 0.0f, "the translation must not survive clear()");
	}

	@Test
	void foreignMixinGateAndOtherThreadsKeepPrivateStacks() throws Exception {
		Matrix3x2fStack shared = acquire(16);
		field("ephemera$stackGate").setInt(null, 0); // foreign mixins merged into the extractor
		Matrix3x2fStack foreign = acquire(16);
		assertNotSame(shared, foreign, "foreign-mixin installs must keep fresh allocations");
		Matrix3x2fStack foreignAgain = acquire(16);
		assertNotSame(foreign, foreignAgain, "no shared stack may be lent while foreign mixins exist");

		field("ephemera$stackGate").setInt(null, 1);
		field("ephemera$renderThread").set(null, new Thread("other"));
		assertNotSame(shared, acquire(16), "off-thread extraction must keep a private stack");
	}

	@Test
	void unexpectedStackSizesStillAllocateFresh() throws Exception {
		Matrix3x2fStack shared = acquire(16);
		Matrix3x2fStack odd = acquire(32);
		assertNotSame(shared, odd, "only the vanilla 16-entry stack participates in reuse");
		assertEquals(0, curr(odd));
	}

	private static int curr(Matrix3x2fStack stack) throws Exception {
		Field f = Matrix3x2fStack.class.getDeclaredField("curr");
		f.setAccessible(true);
		return f.getInt(stack);
	}
}
