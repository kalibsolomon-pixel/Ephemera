package com.ephemera.mixin.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.ephemera.render.gui.GuiSharedPoseStack;
import java.lang.reflect.Field;
import org.joml.Matrix3x2fStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 6B + Review P1 {@link GuiGraphicsExtractorMixin} / {@link GuiSharedPoseStack}
 * pose-stack reuse: vanilla's single outer {@code Gui.extractRenderState} extractor receives one
 * shared stack whose {@code clear()} reproduces a fresh stack exactly, while nested mod extractors,
 * out-of-scope extractors, foreign-mixin installs, off-thread callers, and non-16 callers keep
 * private allocations.
 */
final class Wave6AllocGuiStackTest {
	private Thread previousRenderThread;
	private int previousGate;

	@BeforeEach
	void adoptRenderThread() throws Exception {
		previousRenderThread = (Thread) field("ephemera$renderThread").get(null);
		previousGate = field("ephemera$stackGate").getInt(null);
		field("ephemera$renderThread").set(null, Thread.currentThread());
		field("ephemera$stackGate").setInt(null, 1);
		GuiSharedPoseStack.endVanillaExtract();
	}

	@AfterEach
	void restoreStaticState() throws Exception {
		GuiSharedPoseStack.endVanillaExtract();
		field("ephemera$renderThread").set(null, previousRenderThread);
		field("ephemera$stackGate").setInt(null, previousGate);
	}

	private static Field field(String name) throws Exception {
		Field f = GuiGraphicsExtractorMixin.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private static Matrix3x2fStack acquire(int stackSize) throws Exception {
		java.lang.reflect.Method handler = GuiGraphicsExtractorMixin.class
			.getDeclaredMethod("ephemera$reuseMatrixStack", int.class);
		handler.setAccessible(true);
		return (Matrix3x2fStack) handler.invoke(null, stackSize);
	}

	@Test
	void sharedStackIsReusedAcrossFramesAndClearedPerExtraction() throws Exception {
		GuiSharedPoseStack.beginVanillaExtract();
		Matrix3x2fStack first = acquire(16);
		assertEquals(0, curr(first), "a fresh handout starts with an empty stack");
		assertEquals(1.0f, first.m00(), 0.0f);
		assertEquals(1.0f, first.m11(), 0.0f);
		assertEquals(0.0f, first.m20(), 0.0f);

		first.pushMatrix();
		first.translate(12.0f, -4.0f);
		assertEquals(1, curr(first), "extraction moved the stack pointer");
		GuiSharedPoseStack.endVanillaExtract();

		GuiSharedPoseStack.beginVanillaExtract();
		Matrix3x2fStack second = acquire(16);
		assertSame(first, second, "the extractor stack must be lent across frames");
		assertEquals(0, curr(second), "every handout must reset the stack pointer");
		assertEquals(1.0f, second.m00(), 0.0f, "every handout must reset to the identity pose");
		assertEquals(0.0f, second.m20(), 0.0f, "the translation must not survive clear()");
		GuiSharedPoseStack.endVanillaExtract();
	}

	@Test
	void nestedAndOutOfScopeExtractorsNeverAliasOrClearOuterStack() throws Exception {
		// Outside Gui.extractRenderState: always private.
		Matrix3x2fStack outside1 = acquire(16);
		Matrix3x2fStack outside2 = acquire(16);
		assertNotSame(outside1, outside2, "out-of-scope extractors must not share a stack");

		// Inside Gui.extractRenderState: first gets shared, nested gets private without clobbering outer.
		GuiSharedPoseStack.beginVanillaExtract();
		Matrix3x2fStack outer = acquire(16);
		outer.pushMatrix();
		outer.translate(25.0f, 10.0f);

		Matrix3x2fStack nested = acquire(16);
		assertNotSame(outer, nested, "nested extractor must receive a private stack");
		assertEquals(1, curr(outer), "nested extractor must not reset outer stack depth");
		assertEquals(25.0f, outer.m20(), 0.0f, "nested extractor must not clear outer transform");
		assertEquals(0, curr(nested), "nested extractor starts clean");
		GuiSharedPoseStack.endVanillaExtract();
	}

	@Test
	void foreignMixinGateAndOtherThreadsKeepPrivateStacks() throws Exception {
		GuiSharedPoseStack.beginVanillaExtract();
		Matrix3x2fStack shared = acquire(16);
		GuiSharedPoseStack.endVanillaExtract();

		field("ephemera$stackGate").setInt(null, 0);
		GuiSharedPoseStack.beginVanillaExtract();
		Matrix3x2fStack foreign = acquire(16);
		GuiSharedPoseStack.endVanillaExtract();
		assertNotSame(shared, foreign, "foreign-mixin installs must keep fresh allocations");

		field("ephemera$stackGate").setInt(null, 1);
		field("ephemera$renderThread").set(null, new Thread("other"));
		GuiSharedPoseStack.beginVanillaExtract();
		assertNotSame(shared, acquire(16), "off-thread extraction must keep a private stack");
		GuiSharedPoseStack.endVanillaExtract();
	}

	@Test
	void unexpectedStackSizesStillAllocateFresh() throws Exception {
		GuiSharedPoseStack.beginVanillaExtract();
		Matrix3x2fStack shared = acquire(16);
		GuiSharedPoseStack.endVanillaExtract();

		GuiSharedPoseStack.beginVanillaExtract();
		Matrix3x2fStack odd = acquire(32);
		GuiSharedPoseStack.endVanillaExtract();
		assertNotSame(shared, odd, "only the vanilla 16-entry stack participates in reuse");
		assertEquals(0, curr(odd));
	}

	private static int curr(Matrix3x2fStack stack) throws Exception {
		Field f = Matrix3x2fStack.class.getDeclaredField("curr");
		f.setAccessible(true);
		return f.getInt(stack);
	}
}
