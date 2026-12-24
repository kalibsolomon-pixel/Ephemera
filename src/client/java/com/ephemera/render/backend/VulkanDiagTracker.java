package com.ephemera.render.backend;

import com.ephemera.platform.Win32DisplayRuntime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional zero-overhead per-phase Vulkan frame timing tracker enabled only when
 * {@code -Dephemera.diag.vulkan=true} is passed. Measures wall-clock microseconds spent in
 * {@code acquireNextTexture}, {@code blitFromTexture}, {@code submit} (splitting
 * {@code awaitSubmitted} vs blocking {@code vkWaitSemaphores}), {@code present}, and per-lane
 * worker timings/core placement.
 */
public final class VulkanDiagTracker {
	public static final boolean ENABLED = Boolean.getBoolean("ephemera.diag.vulkan");
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VulkanDiag");

	private static long frames;
	private static long acquireNs;
	private static long harvestNs;
	private static long blitNs;
	private static long submitNs;
	private static long waitSemNs;
	private static long waitAwaitSubNs;
	private static long waitVkNs;
	private static long presentNs;
	private static long workerSubNs;
	private static long workerSubCyc;
	private static long workerSubJobs;
	private static long workerSubECoreHits;
	private static int workerSubCoreMin = Integer.MAX_VALUE;
	private static int workerSubCoreMax = -1;
	private static long workerPreWaitNs;
	private static long workerPresNs;
	private static long workerPresCyc;
	private static long workerAcqNs;
	private static long workerAcqCyc;
	private static long workerJobs;
	private static long workerPresECoreHits;
	private static int workerPresCoreMin = Integer.MAX_VALUE;
	private static int workerPresCoreMax = -1;
	// Present-call wall-time histogram buckets (us): <100, 100-150, 150-200, 200-300, 300-500, 500-1000, >=1000.
	private static final int[] workerPresHist = new int[7];
	private static long workerPresMaxNs;
	private static long lastReportNs;
	private static String lastPresentMode = "?";
	private static long reflexSamples;
	private static long reflexGpuNs;
	private static long reflexIdleNs;
	private static long reflexIdleHits;
	private static long reflexWaitNs;
	private static long reflexMarginNs;
	private static long passesTotal;
	private static long passesResumed;
	private static long foldedColorClears;
	private static long foldedDepthClears;
	private static long fallbackClearFlushes;
	private static long singleStageSubmits;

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
		workerSubJobs++;
	}

	public static synchronized void recordWorkerSubmit(long ns, long cycles, int core) {
		workerSubNs += ns;
		workerSubCyc += cycles;
		workerSubJobs++;
		if (core >= 0) {
			if (core < workerSubCoreMin) workerSubCoreMin = core;
			if (core > workerSubCoreMax) workerSubCoreMax = core;
			if (Win32DisplayRuntime.isEfficiencyCore(core)) workerSubECoreHits++;
		}
	}

	public static synchronized void recordWorkerPresentAcquire(long presNs, long acqNs) {
		workerPresNs += presNs;
		workerAcqNs += acqNs;
		workerJobs++;
	}

	public static synchronized void recordWorkerPresentAcquire(long preWaitNs, long presNs, long presCyc, long acqNs, long acqCyc, int core) {
		workerPreWaitNs += preWaitNs;
		workerPresNs += presNs;
		workerPresCyc += presCyc;
		workerAcqNs += acqNs;
		workerAcqCyc += acqCyc;
		workerJobs++;
		if (presNs > workerPresMaxNs) {
			workerPresMaxNs = presNs;
		}
		int bucket;
		if (presNs < 100_000L) bucket = 0;
		else if (presNs < 150_000L) bucket = 1;
		else if (presNs < 200_000L) bucket = 2;
		else if (presNs < 300_000L) bucket = 3;
		else if (presNs < 500_000L) bucket = 4;
		else if (presNs < 1_000_000L) bucket = 5;
		else bucket = 6;
		workerPresHist[bucket]++;
		if (core >= 0) {
			if (core < workerPresCoreMin) workerPresCoreMin = core;
			if (core > workerPresCoreMax) workerPresCoreMax = core;
			if (Win32DisplayRuntime.isEfficiencyCore(core)) workerPresECoreHits++;
		}
	}

	record WorkerTimings(long submitNs, long presentNs, long acquireNs, long jobs,
		long submitCyc, long subJobs, long preWaitNs, long presentCyc, long acquireCyc,
		int subCoreMin, int subCoreMax, long subECoreHits,
		int presCoreMin, int presCoreMax, long presECoreHits,
		int presH0, int presH1, int presH2, int presH3, int presH4, int presH5, int presH6, long presMaxNs) {
		WorkerTimings(long submitNs, long presentNs, long acquireNs, long jobs) {
			this(submitNs, presentNs, acquireNs, jobs, 0L, 0L, 0L, 0L, 0L,
				Integer.MAX_VALUE, -1, 0L, Integer.MAX_VALUE, -1, 0L, 0, 0, 0, 0, 0, 0, 0, 0L);
		}
	}

	static synchronized WorkerTimings takeWorkerTimings() {
		long maxPres = workerPresMaxNs;
		WorkerTimings timings = new WorkerTimings(workerSubNs, workerPresNs, workerAcqNs, workerJobs,
			workerSubCyc, workerSubJobs, workerPreWaitNs, workerPresCyc, workerAcqCyc,
			workerSubCoreMin, workerSubCoreMax, workerSubECoreHits,
			workerPresCoreMin, workerPresCoreMax, workerPresECoreHits,
			workerPresHist[0], workerPresHist[1], workerPresHist[2], workerPresHist[3],
			workerPresHist[4], workerPresHist[5], workerPresHist[6], maxPres);
		workerSubNs = 0L;
		workerSubCyc = 0L;
		workerSubJobs = 0L;
		workerSubECoreHits = 0L;
		workerSubCoreMin = Integer.MAX_VALUE;
		workerSubCoreMax = -1;
		workerPreWaitNs = 0L;
		workerPresNs = 0L;
		workerPresCyc = 0L;
		workerAcqNs = 0L;
		workerAcqCyc = 0L;
		workerJobs = 0L;
		workerPresECoreHits = 0L;
		workerPresCoreMin = Integer.MAX_VALUE;
		workerPresCoreMax = -1;
		java.util.Arrays.fill(workerPresHist, 0);
		workerPresMaxNs = 0L;
		return timings;
	}

	public static void recordAcquire(long ns) {
		acquireNs += ns;
	}

	public static void recordHarvest(long ns) {
		harvestNs += ns;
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

	public static void recordWaitSemSplit(long totalNs, long awaitSubNs, long vkNs) {
		waitSemNs += totalNs;
		waitAwaitSubNs += awaitSubNs;
		waitVkNs += vkNs;
	}

	public static void recordSingleStageSubmit() {
		singleStageSubmits++;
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

	public static void recordRenderPass(boolean resumed) {
		passesTotal++;
		if (resumed) {
			passesResumed++;
		}
	}

	public static void recordFoldedClear(boolean color, boolean depth) {
		if (color) foldedColorClears++;
		if (depth) foldedDepthClears++;
	}

	public static void recordFallbackClearFlush() {
		fallbackClearFlushes++;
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
			double harvUs = harvestNs * inv;
			double bltUs = blitNs * inv;
			double subUs = submitNs * inv;
			double waitUs = waitSemNs * inv;
			double waitASUs = waitAwaitSubNs * inv;
			double waitVkUs = waitVkNs * inv;
			double qsubUs = Math.max(0.0, subUs - waitUs);
			double presUs = presentNs * inv;
			double cpuRenderUs = Math.max(0.0, totalFrameUs - acqUs - bltUs - subUs - presUs);
			WorkerTimings worker = takeWorkerTimings();
			long wj = Math.max(1L, worker.jobs());
			long sj = Math.max(1L, worker.subJobs());
			double wSubUs = worker.submitNs() / (sj * 1000.0);
			double wPreWUs = worker.preWaitNs() / (wj * 1000.0);
			double wPresUs = worker.presentNs() / (wj * 1000.0);
			double wAcqUs = worker.acquireNs() / (wj * 1000.0);
			double wSubKc = worker.submitCyc() / (sj * 1000.0);
			double wPresKc = worker.presentCyc() / (wj * 1000.0);
			double wAcqKc = worker.acquireCyc() / (wj * 1000.0);
			String subCore = worker.subCoreMax() >= 0
				? String.format("L0=%d..%d(e=%.0f%%)", worker.subCoreMin(), worker.subCoreMax(), 100.0 * worker.subECoreHits() / sj)
				: "L0=?";
			String presCore = worker.presCoreMax() >= 0
				? String.format("L1=%d..%d(e=%.0f%%)", worker.presCoreMin(), worker.presCoreMax(), 100.0 * worker.presECoreHits() / wj)
				: "L1=?";
			LOGGER.info(
				"VkDiag [{}]: fps={} frame={}us | render={}us acq={}us blit={}us(harv={}us) qsub={}us waitSem={}us(as={}us,vk={}us) pres={}us | worker[sub={}us({}kc) preW={}us pres={}us({}kc) acq={}us({}kc) {} {}] 1stage={}%",
				lastPresentMode,
				String.format("%.1f", frames * 1e9 / elapsed),
				String.format("%.0f", totalFrameUs),
				String.format("%.0f", cpuRenderUs),
				String.format("%.0f", acqUs),
				String.format("%.0f", bltUs),
				String.format("%.0f", harvUs),
				String.format("%.0f", qsubUs),
				String.format("%.0f", waitUs),
				String.format("%.0f", waitASUs),
				String.format("%.0f", waitVkUs),
				String.format("%.0f", presUs),
				String.format("%.0f", wSubUs),
				String.format("%.0f", wSubKc),
				String.format("%.0f", wPreWUs),
				String.format("%.0f", wPresUs),
				String.format("%.0f", wPresKc),
				String.format("%.0f", wAcqUs),
				String.format("%.0f", wAcqKc),
				subCore,
				presCore,
				String.format("%.0f", 100.0 * singleStageSubmits / frames)
			);
			if (reflexSamples > 0L || passesTotal > 0L) {
				long rs = Math.max(1L, reflexSamples);
				int slowStalls = worker.presH5() + worker.presH6();
				double slowHz = slowStalls * 1e9 / elapsed;
				LOGGER.info(
					"VkReflex: gpu={}us idle={}us ({}% >15us) wait={}us margin={}us | passes resumed={}/{} ({}%) clears(c={},d={},fb={}) | presHist[<100:{},100-150:{},150-200:{},200-300:{},300-500:{},500-1k:{},>1k:{}] max={}us (>500us={}Hz)",
					String.format("%.0f", reflexGpuNs / (rs * 1000.0)),
					String.format("%.1f", reflexIdleNs / (rs * 1000.0)),
					String.format("%.1f", 100.0 * reflexIdleHits / rs),
					String.format("%.0f", reflexWaitNs * inv),
					String.format("%.0f", reflexMarginNs / 1000.0),
					passesResumed,
					passesTotal,
					String.format("%.1f", passesTotal > 0L ? (100.0 * passesResumed / passesTotal) : 0.0),
					foldedColorClears,
					foldedDepthClears,
					fallbackClearFlushes,
					worker.presH0(), worker.presH1(), worker.presH2(), worker.presH3(),
					worker.presH4(), worker.presH5(), worker.presH6(),
					String.format("%.0f", worker.presMaxNs() / 1000.0),
					String.format("%.0f", slowHz)
				);
			}
			frames = 0L;
			acquireNs = 0L;
			harvestNs = 0L;
			blitNs = 0L;
			submitNs = 0L;
			waitSemNs = 0L;
			waitAwaitSubNs = 0L;
			waitVkNs = 0L;
			presentNs = 0L;
			reflexSamples = 0L;
			reflexGpuNs = 0L;
			reflexIdleNs = 0L;
			reflexIdleHits = 0L;
			reflexWaitNs = 0L;
			passesTotal = 0L;
			passesResumed = 0L;
			foldedColorClears = 0L;
			foldedDepthClears = 0L;
			fallbackClearFlushes = 0L;
			singleStageSubmits = 0L;
			lastReportNs = now;
		}
	}
}
