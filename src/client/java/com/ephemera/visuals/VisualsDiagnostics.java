package com.ephemera.visuals;

import com.ephemera.api.EphemeraApi;
import com.ephemera.api.EphemeraVisibilityProvider;
import com.ephemera.core.diagnostics.FrameBudget;
import com.ephemera.core.diagnostics.FrameHitches;
import com.ephemera.core.diagnostics.FrameMetrics;
import com.ephemera.core.diagnostics.InputCadence;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.diagnostics.MotionTiming;
import com.ephemera.core.pacing.FrameRateLimitPolicy;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.render.culling.EphemeraVisibilityService;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.function.ToIntFunction;

/**
 * Live frame statistics for the settings screen and the diagnostics HUD. Frames are only sampled
 * while a consumer is watching (HUD enabled or the Diagnostics tab open), so the idle cost is one
 * volatile read per frame.
 */
public final class VisualsDiagnostics {
	private static final float[] snapshotFrames = new float[600];
	private static final FrameMetrics METRICS = new FrameMetrics(snapshotFrames.length);
	private static final InputCadence INPUT = new InputCadence();
	private static String inputJitter;
	private static final MotionTiming MOTION = new MotionTiming();
	private static double motionStepMs = Double.NaN;
	private static FrameHitches hitches;
	private static FrameHitches.Snapshot hitchSnapshot;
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

	/** Called immediately before Minecraft consumes mouse movement. Ignore menus and lost focus. */
	public static void onMouseSample(Minecraft mc) {
		if (wasSampling && mc.level != null && mc.isWindowActive() && mc.mouseHandler.isMouseGrabbed()
				&& mc.gui.screen() == null && mc.gui.overlay() == null && !mc.isPaused()) {
			INPUT.sampled(System.nanoTime());
		}
	}

	public static void onMotionStep(double elapsedMs) {
		if (wasSampling) motionStepMs = elapsedMs;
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
				INPUT.reset();
				MOTION.reset();
				motionStepMs = Double.NaN;
				if (hitches == null) hitches = new FrameHitches();
				else hitches.reset();
				hitchSnapshot = null;
				inputJitter = null;
				cacheInitialized = false;
			}
		}
		if (wants) {
			long now = timestampNs != 0L ? timestampNs : System.nanoTime();
			METRICS.recordTimestamp(now);
			INPUT.frame(now);
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.level != null && mc.isWindowActive() && mc.gui.screen() == null
					&& mc.gui.overlay() == null && !mc.isPaused()) {
				hitches.frame(now, targetFps(mc), EphemeraPacerRuntime.detectedRefreshRate(mc), GcCounters.count());
				MOTION.frame(now, motionStepMs, EphemeraPacerRuntime.renderOffsetNs());
			} else {
				hitches.suspend();
				MOTION.suspend();
			}
			motionStepMs = Double.NaN;
		}
	}

	/** Resolve the JVM counters only when sampling gameplay. Negative means unavailable. */
	private static final class GcCounters {
		private static final GarbageCollectorMXBean[] BEANS = findCollectors();

		private static GarbageCollectorMXBean[] findCollectors() {
			try {
				return ManagementFactory.getGarbageCollectorMXBeans().stream()
					.filter(bean -> !FrameHitches.isConcurrentCycle(bean.getName()))
					.toArray(GarbageCollectorMXBean[]::new);
			} catch (SecurityException | LinkageError unavailable) {
				return new GarbageCollectorMXBean[0];
			}
		}

		static long count() {
			long total = 0;
			for (GarbageCollectorMXBean bean : BEANS) {
				long count = bean.getCollectionCount();
				if (count < 0) return -1;
				total += count;
			}
			return BEANS.length == 0 ? -1 : total;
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
			hitchSnapshot = hitches == null ? null : hitches.snapshot();
			METRICS.copyRecentMs(snapshotFrames, snapshotFrames.length);
			double jitter = INPUT.p99Ms();
			inputJitter = Double.isFinite(jitter) ? String.format(Locale.ROOT, "%.2f ms", jitter) : null;
			cachedText = null;
			cachedAtNs = now;
			cacheInitialized = true;
		}
		return cached;
	}

	/** Plot the same frames as the cached percentiles, even on narrow settings screens. */
	public static int copySnapshotPeaks(float[] points, int width) {
		return FrameMetrics.copyPeaks(snapshotFrames, cached.samples(), points, width);
	}

	public static String inputJitter() {
		snapshot();
		return inputJitter;
	}

	public static FrameHitches.Snapshot gameplayHitches() {
		snapshot();
		return hitchSnapshot;
	}

	public static MotionTiming.Peak motionPeak() {
		return MOTION.peak();
	}

	public static MotionTiming.Timeline motionTimeline() {
		return MOTION.timeline();
	}

	public static FrameHitches.Timeline gameplayTimeline() {
		return hitches == null ? null : hitches.timeline();
	}

	public static String hitchText() {
		var stats = gameplayHitches();
		if (stats == null) return Component.translatable("ephemera.stat.inputJitter.idle").getString();
		if (stats.count() == 0) return "0";
		String peak = String.format(Locale.ROOT, "%.1f", stats.worstMs());
		return stats.withGc() < 0
			? Component.translatable("ephemera.stat.hitches.value", stats.count(), peak).getString()
			: Component.translatable("ephemera.stat.hitches.gc", stats.count(), peak, stats.withGc()).getString();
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

	/**
	 * Effective FPS target (reflecting the active limiter: title/menu/unfocused caps, extended cap,
	 * Aurora/capture cap, and VSync refresh rate), or {@code 0} when uncapped. Uses
	 * {@link EphemeraPacerRuntime}'s zero-allocation budget target / cached refresh rate so calling
	 * it from UI color suppliers never triggers uncached monitor queries.
	 */
	public static int targetFps(Minecraft mc) {
		if (EphemeraPacerRuntime.ownsFrameDiagnostics()) {
			return Math.max(0, EphemeraPacerRuntime.budget().effectiveTargetFps());
		}
		if (mc == null || mc.options == null) {
			return 0;
		}
		boolean vsync = mc.options.enableVsync().get();
		int nativeLimit = mc.getFramerateLimitTracker() != null
			? mc.getFramerateLimitTracker().getFramerateLimit()
			: mc.options.framerateLimit().get();
		int capFps = Math.max(0, FrameRateLimitPolicy.resolveEffectiveLimit(
			nativeLimit, mc.options.framerateLimit().get(), VisualsRuntime.cfg().extendedFpsLimit));
		int refreshHz = vsync ? EphemeraPacerRuntime.cachedRefreshRate(mc) : 0;
		return FrameBudget.targetFps(capFps, vsync, refreshHz);
	}

	/**
	 * Shared culling counter lookup for both the Diagnostics HUD and the Diagnostics settings page.
	 * Returns {@code -1} when the provider is absent/no-op, the feature is disabled, no world is
	 * loaded, or its culling mixin is inactive.
	 */
	public static int cullingStat(String mixin, boolean enabled, ToIntFunction<EphemeraVisibilityProvider> count) {
		EphemeraVisibilityProvider provider = visibility();
		// The no-op provider publishes revision zero (and is an enum); Ephemera's revisions start at one.
		if (provider == null || provider instanceof Enum || provider.terrainRevisionStamp() == 0L) {
			return -1;
		}
		if (provider instanceof EphemeraVisibilityService) {
			Minecraft mc = Minecraft.getInstance();
			if (!enabled || mc == null || mc.level == null
				|| !MixinHealth.isApplied("LevelExtractorCullingMixin")
				|| !MixinHealth.isApplied(mixin)) {
				return -1;
			}
		}
		return count.applyAsInt(provider);
	}
}
