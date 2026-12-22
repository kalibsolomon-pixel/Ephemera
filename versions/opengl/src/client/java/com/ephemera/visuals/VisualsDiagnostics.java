package com.ephemera.visuals;

import com.ephemera.core.diagnostics.FrameBudget;
import com.ephemera.core.diagnostics.FrameMetrics;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.pacing.FrameRateLimitPolicy;
import net.minecraft.client.Minecraft;

import java.util.Locale;

/** Measure only while the settings screen is drawing. No background frame hook is needed. */
public final class VisualsDiagnostics {
	private static final FrameMetrics frames = new FrameMetrics(4096, 30_000_000_000L);
	private static final float[] samples = new float[4096];
	private static FrameMetrics.Snapshot snapshot = FrameMetrics.Snapshot.EMPTY;
	private static long nextUpdate;
	private static int count;

	private VisualsDiagnostics() {}

	public static void acquire() {
		frames.reset();
		snapshot = FrameMetrics.Snapshot.EMPTY;
		count = 0;
		nextUpdate = System.nanoTime();
	}

	public static void release() {
		frames.suspend();
	}

	public static void onFrame() {
		long now = System.nanoTime();
		frames.recordTimestamp(now);
		if (now - nextUpdate >= 0L) {
			snapshot = frames.snapshot();
			count = frames.copyRecentMs(samples, samples.length);
			nextUpdate = now + 100_000_000L;
		}
	}

	public static FrameMetrics.Snapshot snapshot() { return snapshot; }

	public static int copySnapshotPeaks(float[] points, int width) {
		return FrameMetrics.copyPeaks(samples, count, points, width);
	}

	public static int targetFps(Minecraft mc) {
		int cap = mc.options.framerateLimit().get();
		return FrameBudget.targetFps(cap >= FrameRateLimitPolicy.VANILLA_UNLIMITED_CUTOFF ? 0 : cap,
			mc.options.enableVsync().get(), mc.getWindow().getRefreshRate());
	}

	public static String report(String version, String minecraft) {
		return String.format(Locale.ROOT,
			"Ephemera %s / Minecraft %s / %s%nSettings screen (%d frames) %.1f FPS, p99 %.2f ms%n%s",
			version, minecraft, backendName(), snapshot.samples(), snapshot.avgFps(), snapshot.p99Ms(),
			MixinHealth.summary());
	}

	public static String backendName() { return "OpenGL"; }
}
