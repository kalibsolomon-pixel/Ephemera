package com.ephemera.render.backend;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional zero-overhead per-phase Vulkan frame timing tracker enabled only when
 * {@code -Dephemera.diag.vulkan=true} is passed. Measures wall-clock microseconds spent in
 * {@code acquireNextTexture}, {@code blitFromTexture}, {@code submit} (including
 * {@code vkWaitSemaphores}), and {@code present}.
 */
public final class VulkanDiagTracker {
	public static final boolean ENABLED = Boolean.getBoolean("ephemera.diag.vulkan");
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VulkanDiag");

	private static long frames;
	private static long acquireNs;
	private static long blitNs;
	private static long submitNs;
	private static long waitSemNs;
	private static long presentNs;
	private static long workerSubNs;
	private static long workerPresNs;
	private static long workerAcqNs;
	private static long workerJobs;
	private static long lastReportNs;
	private static String lastPresentMode = "?";
	private static long reflexSamples;
	private static long reflexGpuNs;
	private static long reflexIdleNs;
	private static long reflexIdleHits;
	private static long reflexWaitNs;
	private static long reflexMarginNs;
	private static long passesTotal;
	private static long passesCoalesced;

	private VulkanDiagTracker() {}

	public static void notePresentMode(String mode, int images) {
		notePresentMode(mode, images, null);
	}

	public static void notePresentMode(String mode, int images, String extra) {
		lastPresentMode = mode + "(" + images + " imgs)";
		if (ENABLED) {
			if (extra != null && !extra.isEmpty()) {
				LOGGER.info("Swapchain configured: {} [{}]", lastPresentMode, extra);
			} else {
				LOGGER.info("Swapchain configured: {}", lastPresentMode);
			}
		}
	}

	public static synchronized void recordWorkerSubmit(long ns) {
		workerSubNs += ns;
	}

	public static synchronized void recordWorkerPresentAcquire(long presNs, long acqNs) {
		workerPresNs += presNs;
		workerAcqNs += acqNs;
		workerJobs++;
	}

	record WorkerTimings(long submitNs, long presentNs, long acquireNs, long jobs) {}

	static synchronized WorkerTimings takeWorkerTimings() {
		WorkerTimings timings = new WorkerTimings(workerSubNs, workerPresNs, workerAcqNs, workerJobs);
		workerSubNs = 0L;
		workerPresNs = 0L;
		workerAcqNs = 0L;
		workerJobs = 0L;
		return timings;
	}

	public static void recordAcquire(long ns) {
		acquireNs += ns;
	}

	public static void recordBlit(long ns) {
		blitNs += ns;
	}

	public static void recordSubmit(long ns) {
		submitNs += ns;
	}

	public static void recordWaitSem(long ns) {
		waitSemNs += ns;
	}

	public static void recordReflexGpu(long gpuBusyNs, long gpuIdleNs, long marginNs) {
		reflexSamples++;
		reflexGpuNs += gpuBusyNs;
		reflexIdleNs += gpuIdleNs;
		if (gpuIdleNs > 15_000L) {
			reflexIdleHits++;
		}
		reflexMarginNs = marginNs;
	}

	public static void recordReflexWait(long waitedNs) {
		reflexWaitNs += waitedNs;
	}

	public static void recordRenderPass(boolean coalesced) {
		passesTotal++;
		if (coalesced) {
			passesCoalesced++;
		}
	}

	public static void recordPresent(long ns) {
		presentNs += ns;
		frames++;
		long now = System.nanoTime();
		if (lastReportNs == 0L) {
			lastReportNs = now;
			return;
		}
		long elapsed = now - lastReportNs;
		if (elapsed >= 2_000_000_000L && frames > 0L) {
			double inv = 1.0 / (frames * 1000.0); // ns -> avg us/frame
			double totalFrameUs = (elapsed / 1000.0) / frames;
			double acqUs = acquireNs * inv;
			double bltUs = blitNs * inv;
			double subUs = submitNs * inv;
			double waitUs = waitSemNs * inv;
			double qsubUs = Math.max(0.0, subUs - waitUs);
			double presUs = presentNs * inv;
			double cpuRenderUs = Math.max(0.0, totalFrameUs - acqUs - bltUs - subUs - presUs);
			WorkerTimings worker = takeWorkerTimings();
			long wj = Math.max(1L, worker.jobs());
			double wSubUs = worker.submitNs() / (wj * 1000.0);
			double wPresUs = worker.presentNs() / (wj * 1000.0);
			double wAcqUs = worker.acquireNs() / (wj * 1000.0);
			LOGGER.info(
				"VkDiag [{}]: fps={} frame={}us | render={}us acq={}us blit={}us qsub={}us waitSem={}us pres={}us | worker[sub={}us pres={}us acq={}us]",
				lastPresentMode,
				String.format("%.1f", frames * 1e9 / elapsed),
				String.format("%.0f", totalFrameUs),
				String.format("%.0f", cpuRenderUs),
				String.format("%.0f", acqUs),
				String.format("%.0f", bltUs),
				String.format("%.0f", qsubUs),
				String.format("%.0f", waitUs),
				String.format("%.0f", presUs),
				String.format("%.0f", wSubUs),
				String.format("%.0f", wPresUs),
				String.format("%.0f", wAcqUs)
			);
			if (reflexSamples > 0L || passesTotal > 0L) {
				long rs = Math.max(1L, reflexSamples);
				LOGGER.info(
					"VkReflex: gpu={}us idle={}us ({}% >15us) wait={}us margin={}us | passes coalesced={}/{} ({}%)",
					String.format("%.0f", reflexGpuNs / (rs * 1000.0)),
					String.format("%.1f", reflexIdleNs / (rs * 1000.0)),
					String.format("%.1f", 100.0 * reflexIdleHits / rs),
					String.format("%.0f", reflexWaitNs * inv),
					String.format("%.0f", reflexMarginNs / 1000.0),
					passesCoalesced,
					passesTotal,
					String.format("%.1f", passesTotal > 0L ? (100.0 * passesCoalesced / passesTotal) : 0.0)
				);
			}
			frames = 0L;
			acquireNs = 0L;
			blitNs = 0L;
			submitNs = 0L;
			waitSemNs = 0L;
			presentNs = 0L;
			reflexSamples = 0L;
			reflexGpuNs = 0L;
			reflexIdleNs = 0L;
			reflexIdleHits = 0L;
			reflexWaitNs = 0L;
			passesTotal = 0L;
			passesCoalesced = 0L;
			lastReportNs = now;
		}
	}
}
