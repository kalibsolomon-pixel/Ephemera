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

	private VisualsDiagnostics() {}

	/** A screen or overlay calls this while it needs live data; pair with {@link #release()}. */
	public static void acquire() {
		if (viewers++ == 0) {
			METRICS.reset();
			cacheInitialized = false;
		}
	}

	public static void release() {
		if (viewers > 0) {
			viewers--;
		}
	}

	public static boolean wantsFrames() {
		return viewers > 0 || VisualsRuntime.cfg().diagnosticsHudOverlay;
	}

	/** Called once per rendered frame. */
	public static void onFrame() {
		if (wantsFrames()) {
			METRICS.recordTimestamp(System.nanoTime());
		}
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
