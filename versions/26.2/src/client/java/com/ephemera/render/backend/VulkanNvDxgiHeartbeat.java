package com.ephemera.render.backend;

import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.Platform;
import org.lwjgl.system.windows.User32;
import org.lwjgl.system.windows.WindowsLibrary;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRWin32Surface;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;
import org.lwjgl.vulkan.VkSurfaceFormatKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.lwjgl.vulkan.VkSwapchainPresentFenceInfoKHR;
import org.lwjgl.vulkan.VkWin32SurfaceCreateInfoKHR;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opt-in Windows NVIDIA Vulkan DXGI presentation heartbeat.
 *
 * <p>On NVIDIA's unified Windows driver ({@code nvoglv64.dll}), submitting ~1,024 Vulkan graphics
 * queue submissions without a Vulkan WSI {@code vkQueuePresentKHR} triggers an internal ~2.5–3.5 ms
 * synchronous CPU housekeeping stall (~11M cycles) inside {@code vkQueueSubmit2KHR}. When
 * {@link VulkanDxgiAsyncPresenter} owns presentation, presenting a hidden, unshown 1×1
 * {@code VK_PRESENT_MODE_IMMEDIATE_KHR} swapchain once every 512 graphics submissions suppresses
 * that recurring stall to the observed noise floor (~180–230 us per beat, ~0.05% frame-time cost)
 * while leaving AMD and Intel untouched.
 *
 * <p>Tracks acquire, submit, and {@code VK_KHR_swapchain_maintenance1} per-image presentation
 * fences independently so no semaphore, command buffer, swapchain, surface, or HWND is ever reused
 * or destroyed while its completion remains unproven. Never calls {@code vkQueueWaitIdle()} or
 * pumps Win32 messages.
 */
public final class VulkanNvDxgiHeartbeat {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VkNvHeartbeat");
	private static final boolean REQUESTED = Platform.get() == Platform.WINDOWS
		&& Boolean.getBoolean("ephemera.vulkan.nvDxgiHeartbeat");
	private static final boolean DXGI_ASYNC_SUBMIT = Boolean.getBoolean("ephemera.vulkan.dxgiAsyncSubmit");
	private static final int INTERVAL = Math.max(64, Math.min(896,
		Integer.getInteger("ephemera.vulkan.nvDxgiHeartbeatInterval", 512)));
	private static final int MIN_CONSECUTIVE_SKIPS = 8;
	private static final long MAX_SKIP_WINDOW_NS = 500_000_000L;
	private static final int MAX_REBUILDS = 1;
	private static final long WARMUP_WAIT_NS = 50_000_000L;
	private static final long PRESENT_FENCE_GAMEPLAY_WAIT_NS = 2_000_000L;
	private static final int WS_EX_TOOLWINDOW = 0x00000080;
	private static final int WS_EX_NOACTIVATE = 0x08000000;
	private static final int WS_POPUP = 0x80000000;

	enum BeatOutcome {
		DISABLED,
		NOT_DUE,
		BUSY,
		PRESENTED,
		REBUILD_SCHEDULED,
		RETIRED,
		DEVICE_LOST
	}

	/** Injectable Vulkan/Win32 operations for deterministic lifecycle and synchronization tests. */
	interface Ops {
		Generation createGeneration();
		int getFenceStatus(long fence);
		int waitForFence(long fence, long timeoutNs);
		int resetFence(long fence);
		int acquireNextImage(long swapchain, long timeoutNs, long acqSem, long acqFence, int[] outImageIndex);
		int submitTransition(Object cmdBuffer, long image, boolean wasInitialized,
							 long waitSem, long signalSem, long submitFence);
		int present(long swapchain, int imageIndex, long waitSem, long presFence);
		void destroyGeneration(Generation gen);
		void onDeviceLost(String operation);
		long nanoTime();
	}

	static final class Generation {
		final long hwnd;
		final long surface;
		final long swapchain;
		final long cmdPool;
		final long[] images;
		final boolean[] imageLayoutInited;
		final long[] presSems;      // indexed by imageIndex
		final long[] presFences;    // indexed by imageIndex (VK_KHR_swapchain_maintenance1)
		final boolean[] presFenceInUse;
		final long[] acqSems;       // indexed by rotating slot
		final long[] acqFences;     // indexed by rotating slot
		final boolean[] acqFenceInUse;
		final long[] submitFences;  // indexed by rotating slot
		final boolean[] submitFenceInUse;
		final Object[] cmdBuffers;  // indexed by rotating slot
		int slotCursor;

		Generation(long hwnd, long surface, long swapchain, long cmdPool,
				   long[] images, long[] presSems, long[] presFences,
				   long[] acqSems, long[] acqFences, long[] submitFences, Object[] cmdBuffers) {
			this.hwnd = hwnd;
			this.surface = surface;
			this.swapchain = swapchain;
			this.cmdPool = cmdPool;
			this.images = images;
			this.imageLayoutInited = new boolean[images.length];
			this.presSems = presSems;
			this.presFences = presFences;
			this.presFenceInUse = new boolean[images.length];
			this.acqSems = acqSems;
			this.acqFences = acqFences;
			this.acqFenceInUse = new boolean[acqFences.length];
			this.submitFences = submitFences;
			this.submitFenceInUse = new boolean[submitFences.length];
			this.cmdBuffers = cmdBuffers;
		}
	}

	/** Pure render-thread state machine managing heartbeat cadence, fences, rebuilds, and teardown. */
	static final class Controller {
		private final Ops ops;
		private final int interval;
		private final int minSkips;
		private final long maxSkipWindowNs;
		private final int maxRebuilds;
		private final int[] acquireOut = new int[1];
		private final List<Generation> retired = new ArrayList<>(2);
		private Generation active;
		private long submitsSincePresent;
		private int consecutiveSkips;
		private long firstSkipNs;
		private int rebuildCount;
		private boolean needsRebuild;
		private boolean permanentlyRetired;
		private boolean deviceLost;
		private long beatsPresented;
		private long gameplayBeats;
		private long gameplayTotalNs;
		private long gameplayMaxNs;
		private long firstGameplayBeatNs;

		Controller(Ops ops, int interval, int minSkips, long maxSkipWindowNs, int maxRebuilds) {
			this.ops = ops;
			this.interval = interval;
			this.minSkips = minSkips;
			this.maxSkipWindowNs = maxSkipWindowNs;
			this.maxRebuilds = maxRebuilds;
		}

		boolean isHealthy() {
			return !permanentlyRetired && !deviceLost && active != null && !needsRebuild;
		}

		boolean hasRetiredGenerations() {
			return !retired.isEmpty();
		}

		boolean hasPendingResources() {
			return active != null || !retired.isEmpty();
		}

		boolean isPermanentlyRetired() {
			return permanentlyRetired || deviceLost;
		}

		boolean isDeviceLost() {
			return deviceLost;
		}

		long submitsSincePresent() {
			return submitsSincePresent;
		}

		long beatsPresented() {
			return beatsPresented;
		}

		long firstGameplayBeatNs() {
			return firstGameplayBeatNs;
		}

		void noteGraphicsSubmit() {
			if (!permanentlyRetired && !deviceLost && active != null) {
				submitsSincePresent++;
			}
		}

		void noteNativePresent() {
			submitsSincePresent = 0L;
			consecutiveSkips = 0;
			firstSkipNs = 0L;
		}

		/**
		 * Initializes or performs a scheduled safe-boundary rebuild, then warms up swapchain images
		 * (up to {@code images.length * 2} bounded attempts to cover duplicate acquires) so one-time
		 * driver swapchain initialization completes before gameplay.
		 */
		boolean ensureReadyAtSafeBoundary() {
			tryReapRetired(0L);
			if (permanentlyRetired || deviceLost) {
				return false;
			}
			if (active != null && !needsRebuild) {
				return true;
			}
			if (needsRebuild) {
				if (rebuildCount >= maxRebuilds) {
					retirePermanently("heartbeat rebuild limit exceeded");
					return false;
				}
				rebuildCount++;
				needsRebuild = false;
			}
			Generation gen = ops.createGeneration();
			if (gen == null) {
				retirePermanently("heartbeat swapchain creation failed");
				return false;
			}
			active = gen;
			submitsSincePresent = 0L;
			consecutiveSkips = 0;
			firstSkipNs = 0L;
			int maxWarmupAttempts = Math.min(6, Math.max(2, gen.images.length * 2));
			int warmed = 0;
			int attempts = 0;
			long t0 = ops.nanoTime();
			while (warmed < gen.images.length && attempts < maxWarmupAttempts) {
				attempts++;
				BeatOutcome out = runBeat(true);
				if (out != BeatOutcome.PRESENTED) {
					if (out == BeatOutcome.REBUILD_SCHEDULED) {
						retirePermanently("heartbeat suboptimal/out-of-date during warmup");
					}
					return false;
				}
				warmed = 0;
				for (boolean inited : gen.imageLayoutInited) {
					if (inited) warmed++;
				}
			}
			long warmUs = (ops.nanoTime() - t0) / 1_000L;
			submitsSincePresent = 0L;
			consecutiveSkips = 0;
			firstSkipNs = 0L;
			LOGGER.info("Initialized Vulkan NVIDIA DXGI heartbeat (interval={} submits, images={}, warmed={}/{} in {} beats / {}us)",
				interval, gen.images.length, warmed, gen.images.length, attempts, warmUs);
			return true;
		}

		BeatOutcome maybeBeatGameplay() {
			tryReapRetired(0L);
			if (permanentlyRetired || deviceLost || active == null || needsRebuild) {
				return BeatOutcome.DISABLED;
			}
			if (submitsSincePresent < interval) {
				return BeatOutcome.NOT_DUE;
			}
			return runBeat(false);
		}

		private BeatOutcome runBeat(boolean warmup) {
			Generation gen = active;
			if (gen == null || permanentlyRetired || deviceLost) {
				return BeatOutcome.DISABLED;
			}
			long t0 = ops.nanoTime();
			int slot = gen.slotCursor % gen.submitFences.length;
			long submitFence = gen.submitFences[slot];
			long acqFence = gen.acqFences[slot];

			// 1. Verify prior submit AND prior acquire on this slot completed before reusing slot syncs.
			if (gen.submitFenceInUse[slot]) {
				int fRes = warmup
					? ops.waitForFence(submitFence, WARMUP_WAIT_NS)
					: ops.getFenceStatus(submitFence);
				if (fRes == VK10.VK_ERROR_DEVICE_LOST) {
					return handleDeviceLost("heartbeat submit fence check");
				}
				if (fRes != VK10.VK_SUCCESS) {
					if (warmup) {
						retirePermanently("warmup submit fence wait res=" + fRes);
						return BeatOutcome.RETIRED;
					}
					return recordSkip(t0, "submit fence busy (res=" + fRes + ")");
				}
				gen.submitFenceInUse[slot] = false;
			}
			if (gen.acqFenceInUse[slot]) {
				int afRes = warmup
					? ops.waitForFence(acqFence, WARMUP_WAIT_NS)
					: ops.getFenceStatus(acqFence);
				if (afRes == VK10.VK_ERROR_DEVICE_LOST) {
					return handleDeviceLost("heartbeat acquire fence check");
				}
				if (afRes != VK10.VK_SUCCESS) {
					if (warmup) {
						retirePermanently("warmup acquire fence wait res=" + afRes);
						return BeatOutcome.RETIRED;
					}
					return recordSkip(t0, "acquire fence busy (res=" + afRes + ")");
				}
				gen.acqFenceInUse[slot] = false;
			}

			// 2. Reset per-slot acquire fence right before acquire; never mark in-use unless acquire succeeds.
			int rafRes = ops.resetFence(acqFence);
			if (rafRes == VK10.VK_ERROR_DEVICE_LOST) {
				return handleDeviceLost("heartbeat reset acquire fence");
			}
			if (rafRes != VK10.VK_SUCCESS) {
				retirePermanently("reset acquire fence res=" + rafRes);
				return BeatOutcome.RETIRED;
			}

			acquireOut[0] = -1;
			long acqTimeout = warmup ? WARMUP_WAIT_NS : 0L;
			int ar = ops.acquireNextImage(gen.swapchain, acqTimeout, gen.acqSems[slot], acqFence, acquireOut);
			if (ar == VK10.VK_ERROR_DEVICE_LOST) {
				return handleDeviceLost("heartbeat vkAcquireNextImageKHR");
			}
			if (ar == VK10.VK_TIMEOUT || ar == VK10.VK_NOT_READY) {
				if (warmup) {
					retirePermanently("warmup acquire timed out (res=" + ar + ")");
					return BeatOutcome.RETIRED;
				}
				return recordSkip(t0, "acquire busy (res=" + ar + ")");
			}
			if (ar == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR || ar == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
				return scheduleRebuildOrRetire("acquire res=" + ar);
			}
			if (ar != VK10.VK_SUCCESS && ar != KHRSwapchain.VK_SUBOPTIMAL_KHR) {
				retirePermanently("acquire unexpected res=" + ar);
				return BeatOutcome.RETIRED;
			}
			// Acquire succeeded: track acqFence immediately so acqSem[slot] can never be destroyed pending.
			gen.acqFenceInUse[slot] = true;
			boolean acquireSuboptimal = (ar == KHRSwapchain.VK_SUBOPTIMAL_KHR);
			int imgIdx = acquireOut[0];
			if (imgIdx < 0 || imgIdx >= gen.images.length) {
				retirePermanently("acquire invalid image index " + imgIdx);
				return BeatOutcome.RETIRED;
			}

			// 3. Verify presentation engine released presSems[imgIdx] via VK_KHR_swapchain_maintenance1 fence.
			long presFence = gen.presFences[imgIdx];
			if (gen.presFenceInUse[imgIdx]) {
				int pfRes = ops.getFenceStatus(presFence);
				if (pfRes == VK10.VK_NOT_READY) {
					pfRes = ops.waitForFence(presFence, warmup ? WARMUP_WAIT_NS : PRESENT_FENCE_GAMEPLAY_WAIT_NS);
				}
				if (pfRes == VK10.VK_ERROR_DEVICE_LOST) {
					return handleDeviceLost("heartbeat present fence wait");
				}
				if (pfRes != VK10.VK_SUCCESS) {
					// acqFenceInUse[slot] is already true, so retired reaping waits for acquire before freeing.
					retirePermanently("present fence unproven for img=" + imgIdx + " res=" + pfRes);
					return BeatOutcome.RETIRED;
				}
				gen.presFenceInUse[imgIdx] = false;
			}

			// 4. Reset submit fence immediately before submit; mark in-use ONLY if vkQueueSubmit accepts it.
			int rfRes = ops.resetFence(submitFence);
			if (rfRes == VK10.VK_ERROR_DEVICE_LOST) {
				return handleDeviceLost("heartbeat reset submit fence");
			}
			if (rfRes != VK10.VK_SUCCESS) {
				retirePermanently("reset submit fence res=" + rfRes);
				return BeatOutcome.RETIRED;
			}

			int sr = ops.submitTransition(
				gen.cmdBuffers[slot],
				gen.images[imgIdx],
				gen.imageLayoutInited[imgIdx],
				gen.acqSems[slot],
				gen.presSems[imgIdx],
				submitFence
			);
			if (sr == VK10.VK_ERROR_DEVICE_LOST) {
				return handleDeviceLost("heartbeat vkQueueSubmit");
			}
			if (sr != VK10.VK_SUCCESS) {
				// Guaranteed rejection (e.g. OOM or CB record failure): submitFence will never signal,
				// so leave submitFenceInUse[slot]=false while acqFenceInUse[slot]=true protects acqSem.
				if (!isGuaranteedRejectedResult(sr)) {
					gen.submitFenceInUse[slot] = true;
				}
				retirePermanently("heartbeat vkQueueSubmit res=" + sr);
				return BeatOutcome.RETIRED;
			}
			gen.submitFenceInUse[slot] = true;
			gen.imageLayoutInited[imgIdx] = true;
			gen.slotCursor = (slot + 1) % gen.submitFences.length;

			int rpfRes = ops.resetFence(presFence);
			if (rpfRes == VK10.VK_ERROR_DEVICE_LOST) {
				return handleDeviceLost("heartbeat reset present fence");
			}
			if (rpfRes != VK10.VK_SUCCESS) {
				retirePermanently("reset present fence res=" + rpfRes);
				return BeatOutcome.RETIRED;
			}

			// 5. Present with per-image semaphore and per-image maintenance1 presentation fence.
			int pr = ops.present(gen.swapchain, imgIdx, gen.presSems[imgIdx], presFence);
			if (pr == VK10.VK_ERROR_DEVICE_LOST) {
				return handleDeviceLost("heartbeat vkQueuePresentKHR");
			}
			if (pr == VK10.VK_SUCCESS || pr == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
				gen.presFenceInUse[imgIdx] = true;
				submitsSincePresent = 0L;
				consecutiveSkips = 0;
				firstSkipNs = 0L;
				beatsPresented++;
				if (!warmup) {
					long dt = Math.max(0L, ops.nanoTime() - t0);
					gameplayBeats++;
					gameplayTotalNs += dt;
					if (dt > gameplayMaxNs) gameplayMaxNs = dt;
					if (gameplayBeats == 1L) {
						firstGameplayBeatNs = dt;
						LOGGER.info("Vulkan NVIDIA DXGI heartbeat first gameplay beat={}us", dt / 1_000L);
					} else if (dt >= 1_000_000L || (gameplayBeats % 100L) == 0L) {
						LOGGER.debug("Vulkan NVIDIA DXGI heartbeat beat#{}={}us (avg={}us, max={}us)",
							gameplayBeats, dt / 1_000L, (gameplayTotalNs / gameplayBeats) / 1_000L, gameplayMaxNs / 1_000L);
					}
				}
				if (acquireSuboptimal || pr == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
					return scheduleRebuildOrRetire("suboptimal beat");
				}
				return BeatOutcome.PRESENTED;
			}
			if (pr == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR || pr == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
				// Per Vulkan WSI spec, OUT_OF_DATE/SURFACE_LOST may still enqueue semaphore waits.
				gen.presFenceInUse[imgIdx] = true;
				return scheduleRebuildOrRetire("present res=" + pr);
			}
			if (!isGuaranteedRejectedResult(pr)) {
				gen.presFenceInUse[imgIdx] = true;
			}
			retirePermanently("heartbeat vkQueuePresentKHR res=" + pr);
			return BeatOutcome.RETIRED;
		}

		private static boolean isGuaranteedRejectedResult(int res) {
			return res == VK10.VK_ERROR_OUT_OF_HOST_MEMORY || res == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY;
		}

		private BeatOutcome recordSkip(long nowNs, String reason) {
			if (consecutiveSkips == 0) {
				firstSkipNs = nowNs;
			}
			consecutiveSkips++;
			if (consecutiveSkips >= minSkips && (nowNs - firstSkipNs) >= maxSkipWindowNs) {
				retirePermanently("heartbeat skipped " + consecutiveSkips + " times over "
					+ ((nowNs - firstSkipNs) / 1_000_000L) + "ms (" + reason + ")");
				return BeatOutcome.RETIRED;
			}
			return BeatOutcome.BUSY;
		}

		private BeatOutcome scheduleRebuildOrRetire(String reason) {
			if (active != null) {
				retired.add(active);
				active = null;
			}
			tryReapRetired(0L);
			if (deviceLost) {
				return BeatOutcome.DEVICE_LOST;
			}
			if (rebuildCount >= maxRebuilds) {
				permanentlyRetired = true;
				LOGGER.warn("Retiring Vulkan NVIDIA DXGI heartbeat permanently after {} (rebuilds={})", reason, rebuildCount);
				return BeatOutcome.RETIRED;
			}
			needsRebuild = true;
			LOGGER.info("Suspending Vulkan NVIDIA DXGI heartbeat for safe-boundary rebuild ({})", reason);
			return BeatOutcome.REBUILD_SCHEDULED;
		}

		private void retirePermanently(String reason) {
			if (active != null) {
				retired.add(active);
				active = null;
			}
			needsRebuild = false;
			permanentlyRetired = true;
			tryReapRetired(0L);
			LOGGER.warn("Disabling Vulkan NVIDIA DXGI heartbeat for this device ({})", reason);
		}

		private BeatOutcome handleDeviceLost(String operation) {
			if (active != null) {
				retired.add(active);
				active = null;
			}
			deviceLost = true;
			permanentlyRetired = true;
			needsRebuild = false;
			ops.onDeviceLost(operation);
			return BeatOutcome.DEVICE_LOST;
		}

		/** Reaps any retired generation whose acquire, submit, and presentation fences are proven signaled. */
		boolean tryReapRetired(long waitDeadlineNs) {
			if (retired.isEmpty()) {
				return true;
			}
			Iterator<Generation> it = retired.iterator();
			while (it.hasNext()) {
				Generation g = it.next();
				if (isGenerationIdle(g, waitDeadlineNs)) {
					ops.destroyGeneration(g);
					it.remove();
				}
			}
			return retired.isEmpty();
		}

		/**
		 * Disarms new beats and destroys all generations whose fences prove complete within
		 * {@code waitNs}. Any generation with an unproven fence is retained intact (never destroyed
		 * early, including surface and HWND) and returns {@code false}.
		 */
		boolean shutdown(long waitNs) {
			permanentlyRetired = true;
			needsRebuild = false;
			if (active != null) {
				retired.add(active);
				active = null;
			}
			if (retired.isEmpty()) {
				return true;
			}
			long deadline = waitNs > 0L ? ops.nanoTime() + waitNs : 0L;
			return tryReapRetired(deadline);
		}

		private boolean isGenerationIdle(Generation g, long waitDeadlineNs) {
			for (int i = 0; i < g.acqFences.length; i++) {
				if (!g.acqFenceInUse[i]) continue;
				if (!isFenceComplete(g.acqFences[i], waitDeadlineNs)) return false;
				g.acqFenceInUse[i] = false;
			}
			for (int i = 0; i < g.submitFences.length; i++) {
				if (!g.submitFenceInUse[i]) continue;
				if (!isFenceComplete(g.submitFences[i], waitDeadlineNs)) return false;
				g.submitFenceInUse[i] = false;
			}
			for (int i = 0; i < g.presFences.length; i++) {
				if (!g.presFenceInUse[i]) continue;
				if (!isFenceComplete(g.presFences[i], waitDeadlineNs)) return false;
				g.presFenceInUse[i] = false;
			}
			return true;
		}

		private boolean isFenceComplete(long fence, long waitDeadlineNs) {
			if (fence == 0L) return true;
			int status = ops.getFenceStatus(fence);
			if (status == VK10.VK_SUCCESS) return true;
			if (status == VK10.VK_ERROR_DEVICE_LOST) {
				latchDeviceLostFromPolling("heartbeat fence teardown check");
				return false;
			}
			if (waitDeadlineNs <= 0L) return false;
			long rem = waitDeadlineNs - ops.nanoTime();
			if (rem <= 0L) return false;
			int wr = ops.waitForFence(fence, rem);
			if (wr == VK10.VK_ERROR_DEVICE_LOST) {
				latchDeviceLostFromPolling("heartbeat fence teardown wait");
				return false;
			}
			return wr == VK10.VK_SUCCESS;
		}

		private void latchDeviceLostFromPolling(String operation) {
			deviceLost = true;
			permanentlyRetired = true;
			needsRebuild = false;
			if (active != null) {
				retired.add(active);
				active = null;
			}
			ops.onDeviceLost(operation);
		}
	}

	/** Live LWJGL Vulkan + Win32 implementation bound to one VkDevice on the render thread. */
	private static final class VulkanOps implements Ops {
		private final VkDevice dev;
		private final VkPhysicalDevice phys;
		private final VkInstance inst;
		private final VkQueue queue;
		private final int queueFamily;

		VulkanOps(VulkanDevice ownerDevice) {
			this.dev = ownerDevice.vkDevice();
			this.phys = dev.getPhysicalDevice();
			this.inst = phys.getInstance();
			this.queue = ownerDevice.graphicsQueue().vkQueue();
			this.queueFamily = ownerDevice.graphicsQueue().queueFamilyIndex();
		}

		@Override
		public Generation createGeneration() {
			long hwnd = 0L;
			long surface = 0L;
			long swapchain = 0L;
			long cmdPool = 0L;
			long[] presSems = null;
			long[] presFences = null;
			long[] acqSems = null;
			long[] acqFences = null;
			long[] submitFences = null;
			try {
				hwnd = User32.CreateWindowEx(
					(IntBuffer) null,
					WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE,
					"STATIC",
					"",
					WS_POPUP,
					0, 0, 1, 1,
					0L, 0L,
					WindowsLibrary.HINSTANCE,
					0L
				);
				if (hwnd == 0L) {
					LOGGER.warn("Vulkan NVIDIA DXGI heartbeat CreateWindowEx failed");
					return null;
				}
				try (MemoryStack st = MemoryStack.stackPush()) {
					VkWin32SurfaceCreateInfoKHR sci = VkWin32SurfaceCreateInfoKHR.calloc(st)
						.sType$Default()
						.hinstance(WindowsLibrary.HINSTANCE)
						.hwnd(hwnd);
					LongBuffer pSurf = st.mallocLong(1);
					int r = VulkanDxgiAsyncPresenter.observeResult(
						dev, KHRWin32Surface.vkCreateWin32SurfaceKHR(inst, sci, null, pSurf), "heartbeat createSurface");
					if (r != VK10.VK_SUCCESS) {
						LOGGER.warn("Vulkan NVIDIA DXGI heartbeat vkCreateWin32SurfaceKHR failed res={}", r);
						cleanupPartial(hwnd, 0L, 0L, 0L, null, null, null, null, null);
						return null;
					}
					surface = pSurf.get(0);

					IntBuffer pSupported = st.mallocInt(1);
					r = KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(phys, queueFamily, surface, pSupported);
					if (r != VK10.VK_SUCCESS || pSupported.get(0) != VK10.VK_TRUE) {
						LOGGER.info("Graphics queue family {} cannot present to hidden heartbeat surface (res={})", queueFamily, r);
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}

					VkSurfaceCapabilitiesKHR caps = VkSurfaceCapabilitiesKHR.calloc(st);
					r = KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(phys, surface, caps);
					if (r != VK10.VK_SUCCESS) {
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}
					if ((caps.supportedCompositeAlpha() & KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR) == 0) {
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}
					int usage = (caps.supportedUsageFlags() & VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) != 0
						? VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
						: (caps.supportedUsageFlags() & VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT);
					if (usage == 0) {
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}

					IntBuffer pFmtCnt = st.mallocInt(1);
					r = KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(phys, surface, pFmtCnt, null);
					int fmtCnt = pFmtCnt.get(0);
					if (r != VK10.VK_SUCCESS || fmtCnt <= 0) {
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}
					VkSurfaceFormatKHR.Buffer fmts = VkSurfaceFormatKHR.calloc(fmtCnt, st);
					r = KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(phys, surface, pFmtCnt, fmts);
					if (r != VK10.VK_SUCCESS && r != VK10.VK_INCOMPLETE) {
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}
					int fmt = fmts.get(0).format();
					int colorSpace = fmts.get(0).colorSpace();
					for (int i = 0; i < Math.min(fmtCnt, pFmtCnt.get(0)); i++) {
						if (fmts.get(i).format() == VK10.VK_FORMAT_B8G8R8A8_UNORM) {
							fmt = VK10.VK_FORMAT_B8G8R8A8_UNORM;
							colorSpace = fmts.get(i).colorSpace();
							break;
						}
					}

					IntBuffer pPmCnt = st.mallocInt(1);
					r = KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(phys, surface, pPmCnt, null);
					int pmCnt = pPmCnt.get(0);
					if (r != VK10.VK_SUCCESS || pmCnt <= 0) {
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}
					IntBuffer pms = st.mallocInt(pmCnt);
					r = KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(phys, surface, pPmCnt, pms);
					if (r != VK10.VK_SUCCESS && r != VK10.VK_INCOMPLETE) {
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}
					boolean hasImmediate = false;
					for (int i = 0; i < Math.min(pmCnt, pPmCnt.get(0)); i++) {
						if (pms.get(i) == KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR) {
							hasImmediate = true;
							break;
						}
					}
					if (!hasImmediate) {
						LOGGER.info("Hidden heartbeat surface does not support VK_PRESENT_MODE_IMMEDIATE_KHR; skipping");
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}

					int minImages = Math.max(2, caps.minImageCount());
					if (caps.maxImageCount() > 0 && minImages > caps.maxImageCount()) {
						minImages = caps.maxImageCount();
					}
					int w = Math.max(caps.minImageExtent().width(), Math.min(1, caps.maxImageExtent().width()));
					int h = Math.max(caps.minImageExtent().height(), Math.min(1, caps.maxImageExtent().height()));
					if (w <= 0 || h <= 0) {
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}

					VkSwapchainCreateInfoKHR swci = VkSwapchainCreateInfoKHR.calloc(st)
						.sType$Default()
						.surface(surface)
						.minImageCount(minImages)
						.imageFormat(fmt)
						.imageColorSpace(colorSpace)
						.imageArrayLayers(1)
						.imageUsage(usage)
						.imageSharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
						.preTransform(caps.currentTransform())
						.compositeAlpha(KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
						.presentMode(KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR)
						.clipped(true);
					swci.imageExtent().set(w, h);
					LongBuffer pSw = st.mallocLong(1);
					r = VulkanDxgiAsyncPresenter.observeResult(
						dev, KHRSwapchain.vkCreateSwapchainKHR(dev, swci, null, pSw), "heartbeat createSwapchain");
					if (r != VK10.VK_SUCCESS) {
						LOGGER.warn("Vulkan NVIDIA DXGI heartbeat vkCreateSwapchainKHR failed res={}", r);
						cleanupPartial(hwnd, surface, 0L, 0L, null, null, null, null, null);
						return null;
					}
					swapchain = pSw.get(0);

					IntBuffer pImgCnt = st.mallocInt(1);
					r = KHRSwapchain.vkGetSwapchainImagesKHR(dev, swapchain, pImgCnt, null);
					int nImg = pImgCnt.get(0);
					if (r != VK10.VK_SUCCESS || nImg <= 0) {
						cleanupPartial(hwnd, surface, swapchain, 0L, null, null, null, null, null);
						return null;
					}
					LongBuffer pImgs = st.mallocLong(nImg);
					r = KHRSwapchain.vkGetSwapchainImagesKHR(dev, swapchain, pImgCnt, pImgs);
					if (r != VK10.VK_SUCCESS) {
						cleanupPartial(hwnd, surface, swapchain, 0L, null, null, null, null, null);
						return null;
					}
					long[] images = new long[nImg];
					for (int i = 0; i < nImg; i++) images[i] = pImgs.get(i);

					int slots = Math.max(2, nImg);
					VkCommandPoolCreateInfo pci = VkCommandPoolCreateInfo.calloc(st)
						.sType$Default()
						.queueFamilyIndex(queueFamily)
						.flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT);
					LongBuffer pPool = st.mallocLong(1);
					r = VulkanDxgiAsyncPresenter.observeResult(
						dev, VK10.vkCreateCommandPool(dev, pci, null, pPool), "heartbeat createCommandPool");
					if (r != VK10.VK_SUCCESS) {
						cleanupPartial(hwnd, surface, swapchain, 0L, null, null, null, null, null);
						return null;
					}
					cmdPool = pPool.get(0);

					VkCommandBufferAllocateInfo cbai = VkCommandBufferAllocateInfo.calloc(st)
						.sType$Default()
						.commandPool(cmdPool)
						.level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
						.commandBufferCount(slots);
					PointerBuffer pCbs = st.mallocPointer(slots);
					r = VulkanDxgiAsyncPresenter.observeResult(
						dev, VK10.vkAllocateCommandBuffers(dev, cbai, pCbs), "heartbeat allocCommandBuffers");
					if (r != VK10.VK_SUCCESS) {
						cleanupPartial(hwnd, surface, swapchain, cmdPool, null, null, null, null, null);
						return null;
					}
					Object[] cmdBuffers = new Object[slots];
					for (int i = 0; i < slots; i++) {
						cmdBuffers[i] = new VkCommandBuffer(pCbs.get(i), dev);
					}

					presSems = new long[nImg];
					presFences = new long[nImg];
					acqSems = new long[slots];
					acqFences = new long[slots];
					submitFences = new long[slots];
					VkSemaphoreCreateInfo semCi = VkSemaphoreCreateInfo.calloc(st).sType$Default();
					VkFenceCreateInfo fenCi = VkFenceCreateInfo.calloc(st).sType$Default()
						.flags(VK10.VK_FENCE_CREATE_SIGNALED_BIT);
					LongBuffer pH = st.mallocLong(1);
					for (int i = 0; i < nImg; i++) {
						r = VulkanDxgiAsyncPresenter.observeResult(
							dev, VK10.vkCreateSemaphore(dev, semCi, null, pH), "heartbeat createPresSem");
						if (r != VK10.VK_SUCCESS) {
							cleanupPartial(hwnd, surface, swapchain, cmdPool, presSems, presFences, acqSems, acqFences, submitFences);
							return null;
						}
						presSems[i] = pH.get(0);
						r = VulkanDxgiAsyncPresenter.observeResult(
							dev, VK10.vkCreateFence(dev, fenCi, null, pH), "heartbeat createPresFence");
						if (r != VK10.VK_SUCCESS) {
							cleanupPartial(hwnd, surface, swapchain, cmdPool, presSems, presFences, acqSems, acqFences, submitFences);
							return null;
						}
						presFences[i] = pH.get(0);
					}
					for (int i = 0; i < slots; i++) {
						r = VulkanDxgiAsyncPresenter.observeResult(
							dev, VK10.vkCreateSemaphore(dev, semCi, null, pH), "heartbeat createAcqSem");
						if (r != VK10.VK_SUCCESS) {
							cleanupPartial(hwnd, surface, swapchain, cmdPool, presSems, presFences, acqSems, acqFences, submitFences);
							return null;
						}
						acqSems[i] = pH.get(0);
						r = VulkanDxgiAsyncPresenter.observeResult(
							dev, VK10.vkCreateFence(dev, fenCi, null, pH), "heartbeat createAcqFence");
						if (r != VK10.VK_SUCCESS) {
							cleanupPartial(hwnd, surface, swapchain, cmdPool, presSems, presFences, acqSems, acqFences, submitFences);
							return null;
						}
						acqFences[i] = pH.get(0);
						r = VulkanDxgiAsyncPresenter.observeResult(
							dev, VK10.vkCreateFence(dev, fenCi, null, pH), "heartbeat createSubmitFence");
						if (r != VK10.VK_SUCCESS) {
							cleanupPartial(hwnd, surface, swapchain, cmdPool, presSems, presFences, acqSems, acqFences, submitFences);
							return null;
						}
						submitFences[i] = pH.get(0);
					}
					return new Generation(hwnd, surface, swapchain, cmdPool,
						images, presSems, presFences, acqSems, acqFences, submitFences, cmdBuffers);
				}
			} catch (Throwable t) {
				LOGGER.warn("Vulkan NVIDIA DXGI heartbeat init error: {}", t.toString());
				cleanupPartial(hwnd, surface, swapchain, cmdPool, presSems, presFences, acqSems, acqFences, submitFences);
				return null;
			}
		}

		@Override
		public int getFenceStatus(long fence) {
			return VulkanDxgiAsyncPresenter.observeResult(
				dev, VK10.vkGetFenceStatus(dev, fence), "heartbeat vkGetFenceStatus");
		}

		@Override
		public int waitForFence(long fence, long timeoutNs) {
			return VulkanDxgiAsyncPresenter.observeResult(
				dev, VK10.vkWaitForFences(dev, fence, true, Math.max(0L, timeoutNs)), "heartbeat vkWaitForFences");
		}

		@Override
		public int resetFence(long fence) {
			return VulkanDxgiAsyncPresenter.observeResult(
				dev, VK10.vkResetFences(dev, fence), "heartbeat vkResetFences");
		}

		@Override
		public int acquireNextImage(long swapchain, long timeoutNs, long acqSem, long acqFence, int[] outImageIndex) {
			int r = KHRSwapchain.vkAcquireNextImageKHR(dev, swapchain, timeoutNs, acqSem, acqFence, outImageIndex);
			return VulkanDxgiAsyncPresenter.observeResult(dev, r, "heartbeat vkAcquireNextImageKHR");
		}

		@Override
		public int submitTransition(Object cmdBuffer, long image, boolean wasInitialized,
									long waitSem, long signalSem, long submitFence) {
			VkCommandBuffer cb = (VkCommandBuffer) cmdBuffer;
			int r = VK10.vkResetCommandBuffer(cb, 0);
			if (r != VK10.VK_SUCCESS) {
				return VulkanDxgiAsyncPresenter.observeResult(dev, r, "heartbeat vkResetCommandBuffer");
			}
			try (MemoryStack st = MemoryStack.stackPush()) {
				VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(st)
					.sType$Default()
					.flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
				r = VK10.vkBeginCommandBuffer(cb, bi);
				if (r != VK10.VK_SUCCESS) {
					return VulkanDxgiAsyncPresenter.observeResult(dev, r, "heartbeat vkBeginCommandBuffer");
				}
				int oldLayout = wasInitialized
					? KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR
					: VK10.VK_IMAGE_LAYOUT_UNDEFINED;
				VkImageMemoryBarrier.Buffer bar = VkImageMemoryBarrier.calloc(1, st);
				bar.get(0).sType$Default()
					.oldLayout(oldLayout)
					.newLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
					.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
					.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
					.image(image);
				bar.get(0).subresourceRange()
					.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
					.baseMipLevel(0)
					.levelCount(1)
					.baseArrayLayer(0)
					.layerCount(1);
				VK10.vkCmdPipelineBarrier(cb,
					VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
					VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
					0, null, null, bar);
				r = VK10.vkEndCommandBuffer(cb);
				if (r != VK10.VK_SUCCESS) {
					return VulkanDxgiAsyncPresenter.observeResult(dev, r, "heartbeat vkEndCommandBuffer");
				}
				VkSubmitInfo si = VkSubmitInfo.calloc(st)
					.sType$Default()
					.waitSemaphoreCount(1)
					.pWaitSemaphores(st.longs(waitSem))
					.pWaitDstStageMask(st.ints(VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT))
					.pCommandBuffers(st.pointers(cb))
					.pSignalSemaphores(st.longs(signalSem));
				// Direct single submission: avoid VulkanSubmitGuard's 3s OOM sleep loop on optional work.
				r = VK10.vkQueueSubmit(queue, si, submitFence);
				return VulkanDxgiAsyncPresenter.observeResult(dev, r, "heartbeat vkQueueSubmit");
			}
		}

		@Override
		public int present(long swapchain, int imageIndex, long waitSem, long presFence) {
			try (MemoryStack st = MemoryStack.stackPush()) {
				VkSwapchainPresentFenceInfoKHR pfInfo = VkSwapchainPresentFenceInfoKHR.calloc(st)
					.sType$Default()
					.swapchainCount(1)
					.pFences(st.longs(presFence));
				VkPresentInfoKHR pi = VkPresentInfoKHR.calloc(st)
					.sType$Default()
					.pNext(pfInfo.address())
					.pWaitSemaphores(st.longs(waitSem))
					.swapchainCount(1)
					.pSwapchains(st.longs(swapchain))
					.pImageIndices(st.ints(imageIndex));
				// Direct single present: handle SUBOPTIMAL/OUT_OF_DATE cleanly without throwing.
				int r = KHRSwapchain.vkQueuePresentKHR(queue, pi);
				return VulkanDxgiAsyncPresenter.observeResult(dev, r, "heartbeat vkQueuePresentKHR");
			}
		}

		@Override
		public void destroyGeneration(Generation g) {
			cleanupPartial(g.hwnd, g.surface, g.swapchain, g.cmdPool,
				g.presSems, g.presFences, g.acqSems, g.acqFences, g.submitFences);
		}

		@Override
		public void onDeviceLost(String operation) {
			VulkanDxgiAsyncPresenter.observeResult(dev, VK10.VK_ERROR_DEVICE_LOST, operation);
		}

		@Override
		public long nanoTime() {
			return System.nanoTime();
		}

		private void cleanupPartial(long hwnd, long surface, long swapchain, long cmdPool,
									long[] presSems, long[] presFences, long[] acqSems,
									long[] acqFences, long[] submitFences) {
			if (submitFences != null) {
				for (long f : submitFences) if (f != 0L) try { VK10.vkDestroyFence(dev, f, null); } catch (Throwable ignored) {}
			}
			if (acqFences != null) {
				for (long f : acqFences) if (f != 0L) try { VK10.vkDestroyFence(dev, f, null); } catch (Throwable ignored) {}
			}
			if (presFences != null) {
				for (long f : presFences) if (f != 0L) try { VK10.vkDestroyFence(dev, f, null); } catch (Throwable ignored) {}
			}
			if (acqSems != null) {
				for (long s : acqSems) if (s != 0L) try { VK10.vkDestroySemaphore(dev, s, null); } catch (Throwable ignored) {}
			}
			if (presSems != null) {
				for (long s : presSems) if (s != 0L) try { VK10.vkDestroySemaphore(dev, s, null); } catch (Throwable ignored) {}
			}
			if (cmdPool != 0L) try { VK10.vkDestroyCommandPool(dev, cmdPool, null); } catch (Throwable ignored) {}
			if (swapchain != 0L) try { KHRSwapchain.vkDestroySwapchainKHR(dev, swapchain, null); } catch (Throwable ignored) {}
			if (surface != 0L) try { KHRSurface.vkDestroySurfaceKHR(inst, surface, null); } catch (Throwable ignored) {}
			if (hwnd != 0L) try { User32.DestroyWindow((IntBuffer) null, hwnd); } catch (Throwable ignored) {}
		}
	}

	// Render-thread-only state tied to the active VkDevice.
	private static VkDevice boundDevice;
	private static Controller controller;
	private static final List<Controller> LINGERING_CONTROLLERS = new ArrayList<>(1);
	private static boolean loggedIneligible;

	private VulkanNvDxgiHeartbeat() {}

	public static boolean isRequested() {
		return REQUESTED;
	}

	static boolean isEligibleDevice(boolean windows, boolean requested, boolean asyncSubmit,
									int vendorId, boolean discrete, boolean hasMaintenanceExt,
									boolean maintenanceFeatureEnabled) {
		return windows && requested && !asyncSubmit
			&& vendorId == VulkanModernCapabilities.VENDOR_NVIDIA
			&& discrete && hasMaintenanceExt && maintenanceFeatureEnabled;
	}

	static boolean isHealthyForCurrentDevice(VkDevice dev) {
		if (!REQUESTED || dev == null) {
			return false;
		}
		Controller c = controller;
		return c != null && boundDevice == dev && c.isHealthy();
	}

	static boolean retiredForDevice(VkDevice dev) {
		Controller c = controller;
		return REQUESTED && dev != null && c != null && boundDevice == dev && c.isPermanentlyRetired();
	}

	static void ensureInitialized(VulkanDevice ownerDevice, int vendorId, boolean discrete) {
		if (!REQUESTED || ownerDevice == null) {
			return;
		}
		VkDevice dev = ownerDevice.vkDevice();
		boolean hasExt = dev != null && dev.getCapabilities().VK_KHR_swapchain_maintenance1;
		boolean hasFeat = VulkanModernCapabilities.swapchainMaintenance1Enabled();
		if (!isEligibleDevice(Win32DisplayRuntime.IS_WINDOWS, REQUESTED, DXGI_ASYNC_SUBMIT,
				vendorId, discrete, hasExt, hasFeat)) {
			if (!loggedIneligible) {
				loggedIneligible = true;
				LOGGER.info("Vulkan NVIDIA DXGI heartbeat requested but ineligible (vendor=0x{}, discrete={}, asyncSubmit={}, maintExt={}, maintFeat={})",
					Integer.toHexString(vendorId), discrete, DXGI_ASYNC_SUBMIT, hasExt, hasFeat);
			}
			return;
		}
		if (CaptureOptimizationService.isCaptureActive()) {
			return;
		}
		if (boundDevice != dev || controller == null) {
			if (controller != null) {
				if (!controller.shutdown(VulkanQueueWait.TEARDOWN_WAIT_NS)) {
					// Prior device still has unproven fences: retain it for teardown and refuse rebind.
					LINGERING_CONTROLLERS.add(controller);
					controller = null;
					boundDevice = null;
					LOGGER.warn("Prior Vulkan NVIDIA DXGI heartbeat generation still pending; refusing rebind");
					return;
				}
			}
			boundDevice = dev;
			controller = new Controller(new VulkanOps(ownerDevice), INTERVAL, MIN_CONSECUTIVE_SKIPS, MAX_SKIP_WINDOW_NS, MAX_REBUILDS);
		}
		controller.ensureReadyAtSafeBoundary();
	}

	public static void noteGraphicsSubmit() {
		if (!REQUESTED) {
			return;
		}
		Controller c = controller;
		if (c != null) {
			c.noteGraphicsSubmit();
		}
	}

	static void noteNativePresent() {
		if (!REQUESTED) {
			return;
		}
		Controller c = controller;
		if (c != null) {
			c.noteNativePresent();
		}
	}

	static void onSafeBoundary(VulkanDevice ownerDevice) {
		if (!REQUESTED || ownerDevice == null) {
			return;
		}
		if (CaptureOptimizationService.isCaptureActive()) {
			return;
		}
		Controller c = controller;
		if (c == null || boundDevice != ownerDevice.vkDevice()) {
			return;
		}
		c.ensureReadyAtSafeBoundary();
	}

	static void tryReapRetired() {
		if (!REQUESTED) {
			return;
		}
		Controller c = controller;
		if (c != null) {
			c.tryReapRetired(0L);
		}
		if (!LINGERING_CONTROLLERS.isEmpty()) {
			LINGERING_CONTROLLERS.removeIf(lc -> lc.tryReapRetired(0L));
		}
	}

	static boolean hasRetiredGenerations() {
		if (!REQUESTED) {
			return false;
		}
		Controller c = controller;
		return (c != null && c.hasRetiredGenerations()) || !LINGERING_CONTROLLERS.isEmpty();
	}

	static void maybeBeat(VulkanDevice ownerDevice, boolean queueIdleAndHealthy) {
		if (!REQUESTED || DXGI_ASYNC_SUBMIT || !queueIdleAndHealthy || ownerDevice == null) {
			return;
		}
		if (CaptureOptimizationService.isCaptureActive()) {
			return;
		}
		Controller c = controller;
		if (c == null || boundDevice != ownerDevice.vkDevice()) {
			return;
		}
		c.maybeBeatGameplay();
	}

	static void destroyForDevice(VkDevice dev, long waitNs) {
		if (!REQUESTED) {
			return;
		}
		Controller c = controller;
		if (c != null && (dev == null || boundDevice == dev)) {
			if (c.shutdown(waitNs)) {
				controller = null;
				boundDevice = null;
			}
		}
		if (!LINGERING_CONTROLLERS.isEmpty()) {
			long deadline = System.nanoTime() + Math.max(0L, waitNs);
			LINGERING_CONTROLLERS.removeIf(lc -> lc.tryReapRetired(deadline));
		}
	}

	static void ensureStoppedForShutdown(long waitNs) {
		if (!REQUESTED) {
			return;
		}
		long deadline = System.nanoTime() + Math.max(0L, waitNs);
		boolean unprovenHealthyDevice = false;
		Controller c = controller;
		if (c != null) {
			long rem = Math.max(0L, deadline - System.nanoTime());
			if (c.shutdown(rem)) {
				controller = null;
				boundDevice = null;
			} else if (c.isDeviceLost()) {
				// Device is already lost: leak unproven optional heartbeat handles safely without throwing.
				controller = null;
				boundDevice = null;
			} else {
				unprovenHealthyDevice = true;
			}
		}
		if (!LINGERING_CONTROLLERS.isEmpty()) {
			Iterator<Controller> it = LINGERING_CONTROLLERS.iterator();
			while (it.hasNext()) {
				Controller lc = it.next();
				if (lc.tryReapRetired(deadline) || lc.isDeviceLost()) {
					it.remove();
				} else {
					unprovenHealthyDevice = true;
				}
			}
		}
		if (unprovenHealthyDevice) {
			throw new IllegalStateException(
				"Vulkan NVIDIA DXGI heartbeat has unproven in-flight fences; aborting unsafe Vulkan teardown");
		}
	}
}
