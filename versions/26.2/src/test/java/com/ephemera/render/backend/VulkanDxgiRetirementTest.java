package com.ephemera.render.backend;

import com.ephemera.platform.RenderPlatform;
import com.mojang.blaze3d.vulkan.VulkanQueue;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VulkanDxgiRetirementTest {
	@BeforeEach
	void setUp() {
		VulkanDxgiAsyncPresenter.resetForTest();
		VulkanAsyncPresenter.resetForTest();
	}

	@AfterEach
	void tearDown() throws Exception {
		VulkanDxgiAsyncPresenter.resetForTest();
		VulkanAsyncPresenter.stopWorkersForTest();
		VulkanAsyncPresenter.useTestHooks(null, null);
		VulkanAsyncPresenter.resetForTest();
	}

	@Test
	void permanentFallbackStillReapsRetiredImportsAndClearsGpuDrainTimeoutViaFrameHooks() {
		AtomicLong counter = new AtomicLong(4L);
		AtomicInteger destroyed = new AtomicInteger();
		VulkanDxgiAsyncPresenter.RetiredOps ops = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override
			public int getCounter(VkDevice dev, long sem, long[] outVal) {
				outVal[0] = counter.get();
				return VK10.VK_SUCCESS;
			}

			@Override
			public void destroyImports(VkDevice dev, long[] imgs, long[] mems) {
				destroyed.incrementAndGet();
			}
		};

		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VulkanDxgiAsyncPresenter.seedRetiredForTest(
			null, new long[]{11L, 12L}, new long[]{21L, 22L},
			new long[]{99L}, new long[]{10L}, true, ops);

		assertFalse(VulkanDxgiAsyncPresenter.isActive(), "permanent fallback must report inactive");
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports(), "retired imports must stay visible for polling");

		// While GPU timeline is still behind (< 10), frame hooks poll without destroying handles prematurely.
		RenderPlatform.onRenderFrameEnd();
		assertEquals(0, destroyed.get());
		assertTrue(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertTrue(VulkanAsyncPresenter.isGpuDrainTimedOut());

		// Once GPU reaches target value (>= 10), RenderPlatform's hook reaps even under permanent fallback.
		counter.set(10L);
		RenderPlatform.onRenderFrameEnd();
		assertEquals(1, destroyed.get(), "retired imports must be freed even after permanent fallback");
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertFalse(VulkanAsyncPresenter.isGpuDrainTimedOut(), "gpuDrainTimedOut must clear once GPU catches up");
	}

	@Test
	void dxgiOnlyFallbackWithDrainedVulkanAllowsSubsequentDualQueueReconfigure() throws Exception {
		AtomicInteger waitIdleCalls = new AtomicInteger();
		VulkanAsyncPresenter.useTestHooks(new VulkanAsyncPresenter.Backend() {
			@Override public void submit(VulkanQueue.Submission submission) {}
			@Override public int present(VulkanAsyncPresenter.Jobs lane, VkQueue q, long sc, long sem, int img, long id) { return VK10.VK_SUCCESS; }
			@Override public long acquire(VulkanAsyncPresenter.Jobs lane, VkDevice dev, long sc, long sem) { return VulkanAsyncPresenter.pack(VK10.VK_SUCCESS, 0); }
			@Override public void waitQueueIdle(VkQueue q) { waitIdleCalls.incrementAndGet(); }
		}, () -> {});

		VkQueue dual = allocate(VkQueue.class);
		VulkanAsyncPresenter.setDualQueue(dual);

		AtomicInteger destroyed = new AtomicInteger();
		VulkanDxgiAsyncPresenter.RetiredOps ops = new VulkanDxgiAsyncPresenter.RetiredOps() {
			@Override public int getCounter(VkDevice dev, long sem, long[] outVal) { return VK10.VK_SUCCESS; }
			@Override public void destroyImports(VkDevice dev, long[] imgs, long[] mems) { destroyed.incrementAndGet(); }
		};

		// Even if gpuDrainTimedOut was previously armed, draining every Vulkan frame (syncCount == 0) must clear it.
		VulkanAsyncPresenter.markGpuDrainTimedOut();
		VkDevice fakeDev = allocate(VkDevice.class);
		VulkanDxgiAsyncPresenter.simulateDxgiOnlyFallbackAfterVulkanDrainedForTest(
			fakeDev, new long[]{1L}, new long[]{2L}, ops);
		assertEquals(1, destroyed.get(), "drained imports should release immediately");
		assertFalse(VulkanDxgiAsyncPresenter.hasRetiredImports());
		assertFalse(VulkanAsyncPresenter.isGpuDrainTimedOut(), "DXGI-only fallback must not arm sticky gpuDrainTimedOut");

		// Subsequent swapchain reconfigure / resize must cleanly tear down dual queue without throwing.
		VulkanAsyncPresenter.setDualQueue(null);
		assertEquals(1, waitIdleCalls.get());
		assertFalse(VulkanAsyncPresenter.isDualQueueActive());
	}

	@Test
	void syncAcquireTimeoutMapsToRecoverableOutOfDateAndDefaultsToOneSecond() {
		assertEquals(1_000_000_000L, VulkanAsyncPresenter.acquireTimeoutNs());
		assertEquals(KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR, VulkanAsyncPresenter.mapSyncAcquireResult(VK12.VK_TIMEOUT));
		assertEquals(VK12.VK_SUCCESS, VulkanAsyncPresenter.mapSyncAcquireResult(VK12.VK_SUCCESS));
		assertEquals(KHRSwapchain.VK_SUBOPTIMAL_KHR, VulkanAsyncPresenter.mapSyncAcquireResult(KHRSwapchain.VK_SUBOPTIMAL_KHR));
		assertEquals(VK12.VK_ERROR_DEVICE_LOST, VulkanAsyncPresenter.mapSyncAcquireResult(VK12.VK_ERROR_DEVICE_LOST));
	}

	@Test
	void handoffInvalidationTriggersWhenDrainFailsOrConsumesAllSpareImages() {
		// Timed-out bounded semaphore drain (< 0) always invalidates swapchain.
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(-1, 6, 2));
		// Zero drained stale images never invalidates.
		assertFalse(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(0, 6, 2));
		// 6 images, surface min 2 -> 4 spare: draining 1..3 keeps swapchain valid (suboptimal only), 4 invalidates.
		assertFalse(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(1, 6, 2));
		assertFalse(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(3, 6, 2));
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(4, 6, 2));
		// Tight swapchain (3 images, min 2 -> 1 spare; or 2 images, min 2 -> 0 spare clamped to 1): draining 1 invalidates.
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(1, 3, 2));
		assertTrue(VulkanAsyncPresenter.shouldInvalidateSwapchainAfterDrain(1, 2, 2));
	}

	@Test
	void slowWsiWarningsAreRateLimitedToFiveSecondCooldown() {
		long t0 = 10_000_000_000L;
		assertTrue(VulkanAsyncPresenter.shouldLogSlowWsi(t0));
		assertFalse(VulkanAsyncPresenter.shouldLogSlowWsi(t0 + 1_000_000_000L));
		assertFalse(VulkanAsyncPresenter.shouldLogSlowWsi(t0 + 4_999_999_999L));
		assertTrue(VulkanAsyncPresenter.shouldLogSlowWsi(t0 + 5_000_000_000L));
		assertFalse(VulkanAsyncPresenter.shouldLogSlowWsi(t0 + 5_000_000_001L));
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) throws Exception {
		Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		f.setAccessible(true);
		Object unsafe = f.get(null);
		return (T) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, type);
	}
}
