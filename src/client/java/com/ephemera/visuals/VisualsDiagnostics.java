package com.ephemera.visuals;

import com.ephemera.api.EphemeraApi;
import com.ephemera.api.EphemeraVisibilityProvider;
import com.ephemera.core.diagnostics.FrameBudget;
import com.ephemera.core.diagnostics.FrameHitches;
import com.ephemera.core.diagnostics.FrameMetrics;
import com.ephemera.core.diagnostics.InputCadence;
import com.ephemera.core.diagnostics.InputTiming;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.diagnostics.MotionTiming;
import com.ephemera.core.diagnostics.StutterRecorder;
import com.ephemera.core.pacing.FrameRateLimitPolicy;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.render.culling.EphemeraVisibilityService;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Optional;
import java.util.function.ToIntFunction;

/** Gameplay-only statistics. Extra probes are enabled only by the recorder or HUD. */
public final class VisualsDiagnostics {
	private static final int HUD_FRAMES = 4096;
	private static final float[] snapshotFrames = new float[262144];
	private static final FrameMetrics METRICS = new FrameMetrics(snapshotFrames.length, StutterRecorder.WINDOW_NS);
	private static StutterRecorder recorder;
	private static StutterRecorder.Capture pinned, latest;
	private static long packetNs, pipelineNs, mouseNs;
	private static java.lang.ref.WeakReference<Object> level;
	private static boolean playing;
	private static final InputCadence INPUT = new InputCadence();
	private static final InputTiming TIMING = new InputTiming();
	private static InputTiming.Snapshot inputTiming;
	private static String inputJitter;
	private static int lastJitterCenti = Integer.MIN_VALUE;
	private static final MotionTiming MOTION = new MotionTiming();
	private static double motionStepMs = Double.NaN;
	private static final FrameHitches HITCHES = new FrameHitches();
	private static FrameHitches.Snapshot hitchSnapshot;
	private static Language lastHitchLang;
	private static int lastHitchCount = Integer.MIN_VALUE;
	private static int lastHitchWorstTenths = Integer.MIN_VALUE;
	private static int lastHitchGc = Integer.MIN_VALUE;
	private static String cachedHitchText;
	private static final StringBuilder FORMAT_SB = new StringBuilder(32);
	private static final FrameText EMPTY_FRAME_TEXT = new FrameText("...", "...", "...", "...", "...");
	private static final long SNAPSHOT_INTERVAL_NS = 250_000_000L;

	private static volatile int viewers;
	private static FrameMetrics.Snapshot cached = FrameMetrics.Snapshot.EMPTY;
	private static FrameText cachedText;
	private static long cachedAtNs;
	private static boolean cacheInitialized;
	private static String backend;
	/** Whether the preceding frame collected detailed timings. */
	private static boolean wasSampling;

	private VisualsDiagnostics() {}

	/** A screen or overlay calls this while it needs live data; pair with {@link #release()}. */
	public static void acquire() {
		viewers++;
		cacheInitialized = false;
	}

	public static void release() {
		if (viewers > 0) {
			viewers--;
			cacheInitialized = false;
		}
	}

	public static boolean recording() {
		return recorder != null;
	}

	public static InputTiming inputProbe() {
		return wasSampling && playing ? TIMING : null;
	}

	public static InputTiming.Snapshot inputTiming() {
		snapshot();
		return inputTiming;
	}

	public static void packetsProcessed(long elapsedNs) {
		packetNs += elapsedNs;
	}

	public static void pipelineCompiled(long elapsedNs) {
		pipelineNs += elapsedNs;
	}

	public static boolean pinCapture() {
		return playing && pinRecent();
	}

	/** Explicit menu action on the frozen gameplay window. */
	public static boolean pinRecent() {
		if (recorder == null) return false;
		var recent = recorder.capture();
		if (recent.worst().isEmpty()) return false;
		pinned = recent;
		return true;
	}

	public static boolean pinned() {
		return pinned != null;
	}

	public static StutterRecorder.Capture capture() {
		if (pinned != null) return pinned;
		if (recorder == null) return null;
		if (latest == null) latest = recorder.capture();
		return latest;
	}

	/** Called immediately before Minecraft consumes mouse movement. Ignore menus and lost focus. */
	public static void onMouseSample(Minecraft mc) {
		if (wasSampling && mc.level != null && mc.isWindowActive() && mc.mouseHandler.isMouseGrabbed()
				&& mc.gui.screen() == null && mc.gui.overlay() == null && !mc.isPaused()) {
			mouseNs = System.nanoTime();
			INPUT.sampled(mouseNs);
		}
	}

	public static void onMotionStep(double elapsedMs) {
		if (wasSampling) motionStepMs = elapsedMs;
	}

	public static void onFrame() {
		onFrame(0L, 0L);
	}

	/** One present-cadence timestamp per frame, or zero for the fallback HUD hook. */
	public static void onFrame(long timestampNs, long acquireNs) {
		Minecraft mc = Minecraft.getInstance();
		Object currentLevel = mc == null ? null : mc.level;
		if (currentLevel == null ? level != null : level == null || !level.refersTo(currentLevel)) {
			level = currentLevel == null ? null : new java.lang.ref.WeakReference<>(currentLevel);
			METRICS.reset();
			wasSampling = playing = cacheInitialized = false;
			recorder = null;
			pinned = latest = null;
			resetDetails();
		}
		var cfg = VisualsRuntime.cfg();
		boolean enabled = currentLevel != null && cfg.stutterRecorder;
		if (enabled != recording()) {
			recorder = enabled ? new StutterRecorder() : null;
			pinned = latest = null;
		}
		boolean details = currentLevel != null && (enabled || cfg.diagnosticsHudOverlay);
		if (details != wasSampling) {
			wasSampling = details;
			resetDetails();
		}
		boolean gameplay = currentLevel != null && mc.isWindowActive() && mc.gui.screen() == null
			&& mc.gui.overlay() == null && !mc.isPaused();
		if (gameplay != playing) {
			playing = gameplay;
			cacheInitialized = false;
			METRICS.suspend();
			HITCHES.suspend();
			MOTION.suspend();
			INPUT.frame(0);
			if (recorder != null) recorder.suspend();
		}
		if (playing) {
			long now = timestampNs != 0L ? timestampNs : System.nanoTime();
			METRICS.recordTimestamp(now);
			if (details) {
				INPUT.frame(now);
				int target = targetFps(mc), refresh = EphemeraPacerRuntime.detectedRefreshRate(mc);
				long gc = GcCounters.count();
				HITCHES.frame(now, target, refresh, gc);
				MOTION.frame(now, motionStepMs, EphemeraPacerRuntime.renderOffsetNs());
				if (recorder != null) {
					int rate = target > 0 && refresh > 0 ? Math.min(target, refresh) : Math.max(target, refresh);
					recorder.frame(now, rate, gc, packetNs, EphemeraPacerRuntime.budget().frameStreamingSpentNs(),
						acquireNs, pipelineNs, mouseNs);
					latest = null;
				}
			}
		}
		packetNs = pipelineNs = mouseNs = 0;
		motionStepMs = Double.NaN;
	}

	private static void resetDetails() {
		INPUT.reset();
		TIMING.reset();
		MOTION.reset();
		HITCHES.reset();
		hitchSnapshot = null;
		inputJitter = null;
		lastJitterCenti = Integer.MIN_VALUE;
		lastHitchCount = Integer.MIN_VALUE;
		cachedHitchText = null;
		cacheInitialized = false;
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
		if (!cacheInitialized || (playing && now - cachedAtNs >= SNAPSHOT_INTERVAL_NS)) {
			cached = viewers > 0 ? METRICS.snapshot() : METRICS.snapshot(HUD_FRAMES);
			hitchSnapshot = HITCHES.snapshot();
			if (viewers > 0) METRICS.copyRecentMs(snapshotFrames, cached.samples());
			double jitter = INPUT.p99Ms();
			inputTiming = TIMING.snapshot();
			if (Double.isFinite(jitter)) {
				int centis = (int) Math.round(jitter * 100.0);
				if (centis != lastJitterCenti || inputJitter == null) {
					lastJitterCenti = centis;
					inputJitter = formatFixed2Ms(centis);
				}
			} else {
				inputJitter = null;
				lastJitterCenti = Integer.MIN_VALUE;
			}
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
		return HITCHES.timeline();
	}

	public static String hitchText() {
		var stats = gameplayHitches();
		Language lang = Language.getInstance();
		if (stats == null) {
			if (lastHitchLang != lang || lastHitchCount != -1 || cachedHitchText == null) {
				lastHitchLang = lang;
				lastHitchCount = -1;
				cachedHitchText = Component.translatable("ephemera.stat.inputJitter.idle").getString();
			}
			return cachedHitchText;
		}
		if (stats.count() == 0) return "0";
		int worstTenths = (int) Math.round(stats.worstMs() * 10.0);
		if (lastHitchLang == lang && stats.count() == lastHitchCount
				&& worstTenths == lastHitchWorstTenths && stats.withGc() == lastHitchGc && cachedHitchText != null) {
			return cachedHitchText;
		}
		lastHitchLang = lang;
		lastHitchCount = stats.count();
		lastHitchWorstTenths = worstTenths;
		lastHitchGc = stats.withGc();
		String peak = formatFixed1(worstTenths);
		cachedHitchText = stats.withGc() < 0
			? Component.translatable("ephemera.stat.hitches.value", stats.count(), peak).getString()
			: Component.translatable("ephemera.stat.hitches.gc", stats.count(), peak, stats.withGc()).getString();
		return cachedHitchText;
	}

	public record FrameText(String fps, String median, String onePercentLow, String pointOnePercentLow, String p99) {}

	public static FrameText frameText() {
		FrameMetrics.Snapshot s = snapshot();
		if (cachedText == null) {
			cachedText = s.samples() == 0 ? EMPTY_FRAME_TEXT
				: new FrameText(
					formatIntSuffix((int) Math.round(s.avgFps()), " avg"),
					formatFixed2Ms((int) Math.round(s.medianMs() * 100.0)),
					formatIntSuffix((int) Math.round(s.onePercentLowFps()), " fps"),
					s.hasPointOnePercentLow() ? formatIntSuffix((int) Math.round(s.pointOnePercentLowFps()), " fps") : "...",
					formatFixed2Ms((int) Math.round(s.p99Ms() * 100.0)));
		}
		return cachedText;
	}

	private static String formatIntSuffix(int value, String suffix) {
		FORMAT_SB.setLength(0);
		FORMAT_SB.append(value).append(suffix);
		return FORMAT_SB.toString();
	}

	private static String formatFixed1(int tenths) {
		FORMAT_SB.setLength(0);
		if (tenths < 0) {
			FORMAT_SB.append('-');
			tenths = -tenths;
		}
		FORMAT_SB.append(tenths / 10).append('.').append(tenths % 10);
		return FORMAT_SB.toString();
	}

	private static String formatFixed2Ms(int centis) {
		FORMAT_SB.setLength(0);
		if (centis < 0) {
			FORMAT_SB.append('-');
			centis = -centis;
		}
		int frac = centis % 100;
		FORMAT_SB.append(centis / 100).append('.');
		if (frac < 10) FORMAT_SB.append('0');
		FORMAT_SB.append(frac).append(" ms");
		return FORMAT_SB.toString();
	}

	public static String backendName() {
		if (backend == null) {
			backend = RenderPlatform.deviceBackendName();
			if (backend == null) {
				Optional<EphemeraApi.Service> api = EphemeraApi.get();
				return api.isPresent() ? api.get().capabilities().graphicsBackend() : "UNKNOWN";
			}
		}
		return RenderPlatform.decorateBackendName(backend);
	}

	public static EphemeraVisibilityProvider visibility() {
		Optional<EphemeraApi.Service> api = EphemeraApi.get();
		return api.isPresent() ? api.get().visibility() : null;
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
