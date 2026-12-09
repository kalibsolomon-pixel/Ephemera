package com.ephemera.visuals;

import com.ephemera.api.EphemeraApi;
import com.ephemera.api.EphemeraVisibilityProvider;
import com.ephemera.core.diagnostics.FrameMetrics;
import com.ephemera.platform.RenderPlatform;
import net.minecraft.client.Minecraft;

import java.util.Locale;

/**
 * Live frame statistics for the settings screen and the diagnostics HUD. Frames are only sampled
 * while a consumer is watching (HUD enabled or the Diagnostics tab open), so the idle cost is one
 * volatile read per frame.
 */
public final class VisualsDiagnostics {
	private static final FrameMetrics METRICS = new FrameMetrics(600);
	private static final long SNAPSHOT_INTERVAL_NS = 250_000_000L;

	private static volatile int viewers;
	private static FrameMetrics.Snapshot cached = FrameMetrics.Snapshot.EMPTY;
	private static FrameText cachedText;
	private static long cachedAtNs;
	private static boolean cacheInitialized;
	private static String backend;
	/** Sampling state as of the previous {@link #onFrame(long)}; drives fresh-window resets. */
	private static boolean wasSampling;

	private VisualsDiagnostics() {}

	/** A screen or overlay calls this while it needs live data; pair with {@link #release()}. */
	public static void acquire() {
		viewers++;
	}

	public static void release() {
		if (viewers > 0) {
			viewers--;
		}
	}

	public static boolean wantsFrames() {
		return viewers > 0 || VisualsRuntime.cfg().diagnosticsHudOverlay;
	}

	/** Called once per rendered frame; samples the clock only while a consumer is watching. */
	public static void onFrame() {
		onFrame(0L);
	}

	/**
	 * Called exactly once per rendered frame with the frame's present-cadence timestamp
	 * ({@code System.nanoTime()} ticks), or {@code 0} to read the clock only while sampling.
	 */
	public static void onFrame(long timestampNs) {
		boolean wants = wantsFrames();
		if (wants != wasSampling) {
			wasSampling = wants;
			if (wants) {
				// Fresh window only when sampling actually starts. Opening the settings screen while
				// the HUD overlay is already watching must not wipe the live stats it is showing, and
				// a fresh start must not fold the idle gap into its first sample (a stale
				// lastFrameNs would otherwise record a multi-minute "frame").
				METRICS.reset();
				cacheInitialized = false;
			}
		}
		if (wants) {
			METRICS.recordTimestamp(timestampNs != 0L ? timestampNs : System.nanoTime());
		}
	}

	/**
	 * Copies the most recent frame durations (ms, oldest to newest) into {@code dst} for
	 * sparklines, returning how many were written. Zero-allocation.
	 */
	public static int copyRecentFrameMs(float[] dst, int maxCount) {
		if (dst == null || maxCount <= 0) {
			return 0;
		}
		return METRICS.copyRecentMs(dst, maxCount);
	}

	public static FrameMetrics.Snapshot snapshot() {
		long now = System.nanoTime();
		if (!cacheInitialized || now - cachedAtNs >= SNAPSHOT_INTERVAL_NS) {
			cached = METRICS.snapshot();
			cachedText = null;
			cachedAtNs = now;
			cacheInitialized = true;
		}
		return cached;
	}

	public record FrameText(String fps, String median, String onePercentLow, String pointOnePercentLow, String p99) {}

	public static FrameText frameText() {
		FrameMetrics.Snapshot s = snapshot();
		if (cachedText == null) {
			cachedText = s.samples() == 0 ? new FrameText("...", "...", "...", "...", "...")
				: new FrameText(String.format(Locale.ROOT, "%.0f avg / %d now", s.avgFps(), Minecraft.getInstance().getFps()),
					String.format(Locale.ROOT, "%.2f ms", s.medianMs()),
					String.format(Locale.ROOT, "%.0f fps", s.onePercentLowFps()),
					String.format(Locale.ROOT, "%.0f fps", s.pointOnePercentLowFps()),
					String.format(Locale.ROOT, "%.2f ms", s.p99Ms()));
		}
		return cachedText;
	}

	public static String backendName() {
		if (backend == null) {
			backend = RenderPlatform.deviceBackendName();
			if (backend == null) {
				return EphemeraApi.get().map(s -> s.capabilities().graphicsBackend()).orElse("UNKNOWN");
			}
		}
		return RenderPlatform.decorateBackendName(backend);
	}

	public static EphemeraVisibilityProvider visibility() {
		return EphemeraApi.get().map(EphemeraApi.Service::visibility).orElse(null);
	}
}
