package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.PoseStack;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the Wave 2A {@link FrameSubmitMatrixPool} changes: dynamic growth past the previous
 * 4096/2048 caps (dense crowds must never fall back to heap allocation), pooled instance reuse
 * across frame rewinds, and the idle-frame trim back to the baseline footprint.
 */
final class Wave2HotPathMatrixPoolTest {
    private Thread previousRenderThread;

    @BeforeEach
    void adoptRenderThreadLatch() throws Exception {
        previousRenderThread = (Thread) renderThreadField().get(null);
        renderThreadField().set(null, Thread.currentThread());
        FrameSubmitMatrixPool.release();
    }

    @AfterEach
    void restoreRenderThreadLatch() throws Exception {
        renderThreadField().set(null, previousRenderThread);
    }

    private static Field renderThreadField() throws Exception {
        Field f = FrameSubmitMatrixPool.class.getDeclaredField("renderThread");
        f.setAccessible(true);
        return f;
    }

    private static Field arrayField(String name) throws Exception {
        Field f = FrameSubmitMatrixPool.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Field intField(String name) throws Exception {
        Field f = FrameSubmitMatrixPool.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    @Test
    void offThreadCopiesStayInvocationOwned() {
        PoseStack stack = new PoseStack();
        PoseStack.Pose src = stack.last();
        PoseStack.Pose first = FrameSubmitMatrixPool.copyPose(src);
        PoseStack.Pose second = FrameSubmitMatrixPool.copyPose(src);
        assertNotSame(src, first);
        assertNotSame(first, second, "off-thread copies must not be pooled");
        Matrix4f m1 = FrameSubmitMatrixPool.copyMatrix4f(src.pose());
        Matrix4f m2 = FrameSubmitMatrixPool.copyMatrix4f(src.pose());
        assertNotSame(m1, m2, "off-thread matrix copies must not be pooled");
    }

    @Test
    void pooledPosesAreReusedAcrossRewindsAndGrowPastOldCap() throws Exception {
        PoseStack stack = new PoseStack();
        PoseStack.Pose src = stack.last();

        PoseStack.Pose warm = FrameSubmitMatrixPool.copyPose(src);
        assertNotSame(src, warm);
        FrameSubmitMatrixPool.resetFrame();
        assertSame(warm, FrameSubmitMatrixPool.copyPose(src),
            "the arena rewinds once per frame, so index 0 must reuse the same pooled Pose");

        // 5000 poses in a single frame: the previous MAX_POSES=4096 cap fell back to fresh heap
        // copies above 4096; the pool must now retain (and later reuse) every one of them.
        FrameSubmitMatrixPool.resetFrame();
        PoseStack.Pose tail = null;
        for (int i = 0; i < 5000; i++) {
            tail = FrameSubmitMatrixPool.copyPose(src);
        }
        FrameSubmitMatrixPool.resetFrame();
        PoseStack.Pose retail = null;
        for (int i = 0; i < 5000; i++) {
            retail = FrameSubmitMatrixPool.copyPose(src);
        }
        assertSame(tail, retail, "pose index 4999 must be pooled, not a per-frame heap fallback");

        PoseStack.Pose[] poses = (PoseStack.Pose[]) arrayField("poses").get(null);
        assertTrue(poses.length >= 5000, "backing array must have grown to cover the frame");
        assertEquals(5000, intField("poseUsed").get(null));
        FrameSubmitMatrixPool.resetFrame();
        assertEquals(0, intField("poseUsed").get(null));
    }

    @Test
    void pooledMatricesGrowPastOldCapAndCapBoundsFallback() throws Exception {
        Matrix4f src = new Matrix4f().translation(1.0f, 2.0f, 3.0f);

        Matrix4f pooled = FrameSubmitMatrixPool.copyMatrix4f(src);
        assertNotSame(src, pooled);
        assertEquals(src, pooled);
        FrameSubmitMatrixPool.resetFrame();
        assertSame(pooled, FrameSubmitMatrixPool.copyMatrix4f(src),
            "index 0 must reuse the same pooled Matrix4f after rewind");

        FrameSubmitMatrixPool.resetFrame();
        Matrix4f tail = null;
        for (int i = 0; i < 8500; i++) {
            tail = FrameSubmitMatrixPool.copyMatrix4f(src);
        }
        Matrix4f[] matrices = (Matrix4f[]) arrayField("matrices").get(null);
        int maxMatrices = (int) intField("MAX_MATRICES").get(null);
        assertTrue(matrices.length >= 8192, "backing array must grow toward the raised cap");

        FrameSubmitMatrixPool.resetFrame();
        Matrix4f retail = null;
        for (int i = 0; i < 8500; i++) {
            retail = FrameSubmitMatrixPool.copyMatrix4f(src);
        }
        if (8500 <= maxMatrices) {
            assertSame(tail, retail);
        } else {
            // index 8499 sits past the cap by design: it stays a fresh heap copy every frame.
            assertNotSame(tail, retail);
            assertEquals(src, retail);
        }
    }

    @Test
    void idleFramesTrimBackingArraysToBaseline() throws Exception {
        PoseStack stack = new PoseStack();
        PoseStack.Pose src = stack.last();
        for (int i = 0; i < 900; i++) {
            FrameSubmitMatrixPool.copyPose(src);
        }
        Matrix4f msrc = new Matrix4f();
        for (int i = 0; i < 300; i++) {
            FrameSubmitMatrixPool.copyMatrix4f(msrc);
        }
        FrameSubmitMatrixPool.resetFrame();
        assertTrue(((PoseStack.Pose[]) arrayField("poses").get(null)).length >= 900);

        int idleFramesNeeded = (int) intField("IDLE_FRAMES_BEFORE_TRIM").get(null);
        intField("idleFrames").set(null, idleFramesNeeded - 1);
        // One quiet frame (usage under the trim baselines) completes the idle streak and trims.
        FrameSubmitMatrixPool.resetFrame();
        assertEquals(256, ((PoseStack.Pose[]) arrayField("poses").get(null)).length,
            "quiet frames must shrink the pose arena back to the trim baseline");
        assertEquals(128, ((Matrix4f[]) arrayField("matrices").get(null)).length,
            "quiet frames must shrink the matrix arena back to the trim baseline");
        assertEquals(0, intField("poseAllocated").get(null));
        assertEquals(0, intField("matrixAllocated").get(null));

        // Busy usage resets the idle streak: a spike frame must not trim behind itself.
        for (int i = 0; i < 900; i++) {
            FrameSubmitMatrixPool.copyPose(src);
        }
        FrameSubmitMatrixPool.resetFrame();
        assertEquals(0, intField("idleFrames").get(null));
        assertEquals(1024, ((PoseStack.Pose[]) arrayField("poses").get(null)).length,
            "the pool regrows geometrically after a trim");
    }
}
