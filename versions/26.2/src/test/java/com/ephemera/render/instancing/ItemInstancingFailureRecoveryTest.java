package com.ephemera.render.instancing;

import static org.junit.jupiter.api.Assertions.*;

import com.ephemera.core.render.InstanceRecordLayout;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.item.ItemDisplayContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Fault-injection tests for {@link ItemInstancing} verifying that a capture failure after an
 * earlier successful enchanted item never causes double GPU+CPU foil emission, rolls back the
 * failing item cleanly, and preserves exact 1 surface + 1 foil accounting per submit.
 */
class ItemInstancingFailureRecoveryTest {

	@AfterEach
	void tearDown() {
		ItemInstancing.endGroup();
		InstancingPolicy.onResourceReload();
	}

	private static ItemFeatureRenderer.Submit enchantedSubmit() {
		PoseStack stack = new PoseStack();
		stack.translate(1.0f, 2.0f, 3.0f);
		return new ItemFeatureRenderer.Submit(
			stack.last().copy(),
			ItemDisplayContext.THIRD_PERSON_RIGHT_HAND,
			0x00F000F0,
			0,
			0,
			null,
			List.of(),
			ItemStackRenderState.FoilType.STANDARD
		);
	}

	@Test
	void laterCaptureFailurePreservesEarlierCapturedFoilAndDrawsEachItemExactlyOnce() {
		ModelInstancing.Cycle cycle = new ModelInstancing.Cycle();
		ModelInstancing.Plan plan = new ModelInstancing.Plan();
		ModelGeometry geom = ModelGeometry.forItem(24, 0);
		int texels = geom.instanceTexels();
		long expectedBytes = (long) texels * InstanceRecordLayout.TEXEL_BYTES;

		ModelInstancing.Batch baseBatch = cycle.acquire();
		ModelInstancing.Batch glintBatch = cycle.acquire();
		// Use two distinct batch paths without requiring Blaze3D RenderType bootstrap:
		// base call runs first (call 0, 2, ...), glint call runs second (call 1, 3, ...).
		AtomicInteger resolveCalls = new AtomicInteger();
		ItemInstancing.BatchResolver alternatingResolver = (p, c, t, g) -> {
			boolean isBase = (resolveCalls.getAndIncrement() & 1) == 0;
			ModelInstancing.Batch b = isBase ? baseBatch : glintBatch;
			if (!p.batches.contains(b)) {
				b.geometry = g;
				if (isBase) {
					p.batches.add(p.surfaces++, b);
				} else {
					p.batches.add(b);
				}
			}
			return b;
		};

		ItemFeatureRenderer.Submit item1 = enchantedSubmit();
		ItemFeatureRenderer.Submit item2 = enchantedSubmit();
		ItemFeatureRenderer.Submit item3 = enchantedSubmit();
		List<ItemFeatureRenderer.Submit> submits = List.of(item1, item2, item3);

		AtomicInteger writeCalls = new AtomicInteger();
		ItemInstancing.SinglePoseWriter faultOnSecond = (pose, addr, color, light, overlay) -> {
			if (writeCalls.getAndIncrement() == 1) {
				throw new IllegalStateException("Injected capture failure on item #2");
			}
			ModelPoseCapture.writeSinglePose(pose, addr, color, light, overlay);
		};

		ItemInstancing.beginGroupForTest(cycle, plan);
		int[] cpuSurfaceDraws = new int[submits.size()];
		int[] cpuFoilDraws = new int[submits.size()];
		int[] gpuSurfaceDraws = new int[submits.size()];
		int[] gpuFoilDraws = new int[submits.size()];

		// Phase 1: main-submit loop (vanilla buildGroup finishes all main submits before foil loop).
		for (int i = 0; i < submits.size(); i++) {
			boolean captured = ItemInstancing.captureTransaction(
				submits.get(i), null, null, geom, -1, true, null, alternatingResolver, faultOnSecond);
			if (captured) {
				gpuSurfaceDraws[i]++;
				gpuFoilDraws[i]++;
			} else {
				cpuSurfaceDraws[i]++;
			}
		}

		// Item #1 succeeded; item #2 failed and rolled back cleanly; item #3 bypassed after disable.
		assertEquals(1, baseBatch.instances(), "item #1 GPU base instance must remain intact");
		assertEquals(1, glintBatch.instances(), "item #1 GPU glint instance must remain intact");
		assertEquals(expectedBytes, baseBatch.dataBytes(), "failed item #2 base bytes must be unreserved");
		assertEquals(expectedBytes, glintBatch.dataBytes(), "failed item #2 glint bytes must be unreserved");
		assertEquals((long) texels * 2L, cycle.texels(), "only item #1 texels should be charged");
		assertEquals(2, plan.size());
		assertEquals(1, plan.surfaces);

		// Phase 2: foil-submit loop (must still recognize item #1 as captured even after currentPlan cleared!).
		for (int i = 0; i < submits.size(); i++) {
			if (!ItemInstancing.wasCapturedForFoil(submits.get(i))) {
				cpuFoilDraws[i]++;
			}
		}

		// Verify exact 1 surface + 1 foil per item with zero double-foil on item #1.
		assertEquals(1, gpuSurfaceDraws[0]);
		assertEquals(1, gpuFoilDraws[0]);
		assertEquals(0, cpuSurfaceDraws[0]);
		assertEquals(0, cpuFoilDraws[0], "item #1 must NOT emit duplicate CPU foil after item #2 failed");

		for (int i = 1; i < submits.size(); i++) {
			assertEquals(0, gpuSurfaceDraws[i]);
			assertEquals(0, gpuFoilDraws[i]);
			assertEquals(1, cpuSurfaceDraws[i], "item #" + (i + 1) + " must fall back to CPU surface");
			assertEquals(1, cpuFoilDraws[i], "item #" + (i + 1) + " must fall back to CPU foil");
		}

		// endGroup() clears CAPTURED identities cleanly for the next group.
		ItemInstancing.endGroup();
		assertFalse(ItemInstancing.wasCapturedForFoil(item1), "endGroup must clear captured foil identities");
		cycle.finish();
	}

	@Test
	void failureOnFirstItemRemovesEmptyBatchesAndLeavesNoCapturedFoil() {
		ModelInstancing.Cycle cycle = new ModelInstancing.Cycle();
		ModelInstancing.Plan plan = new ModelInstancing.Plan();
		ModelGeometry geom = ModelGeometry.forItem(16, 0);

		ModelInstancing.Batch baseBatch = cycle.acquire();
		ModelInstancing.Batch glintBatch = cycle.acquire();
		AtomicInteger resolveCalls = new AtomicInteger();
		ItemInstancing.BatchResolver alternatingResolver = (p, c, t, g) -> {
			boolean isBase = (resolveCalls.getAndIncrement() & 1) == 0;
			ModelInstancing.Batch b = isBase ? baseBatch : glintBatch;
			if (!p.batches.contains(b)) {
				b.geometry = g;
				if (isBase) {
					p.batches.add(p.surfaces++, b);
				} else {
					p.batches.add(b);
				}
			}
			return b;
		};

		ItemFeatureRenderer.Submit item1 = enchantedSubmit();
		ItemInstancing.beginGroupForTest(cycle, plan);
		boolean captured = ItemInstancing.captureTransaction(
			item1, null, null, geom, -1, true, null, alternatingResolver,
			(pose, addr, color, light, overlay) -> { throw new RuntimeException("Injected first-item failure"); });

		assertFalse(captured);
		assertTrue(plan.isEmpty(), "empty base and glint batches must be removed on first-item rollback");
		assertEquals(0, plan.surfaces);
		assertEquals(0L, baseBatch.dataBytes());
		assertEquals(0L, glintBatch.dataBytes());
		assertEquals(0L, cycle.texels());
		assertFalse(ItemInstancing.wasCapturedForFoil(item1));
		ItemInstancing.endGroup();
		cycle.finish();
	}
}
