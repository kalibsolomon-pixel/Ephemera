package benchprobe;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Compares two settings inside one run ({@code -Dephemera.bench.ab=guiHudRefreshPacing,...}): flips
 * the named boolean options of Ephemera's config every {@link #HOLD_NS} and books each frame under
 * the state it ran in. Separate launches differ by up to 20%, alternating halves of one do not.
 * Only options that apply live can be compared.
 */
public final class AbSwitch {
	private static final String FIELDS = System.getProperty("ephemera.bench.ab", "");
	public static final boolean ENABLED = !FIELDS.isBlank();
	private static final long HOLD_NS = 500_000_000L, SETTLE_NS = 50_000_000L;

	private static final class Arm {
		final long[] frames = new long[200_000];
		final long[] renders = new long[200_000];
		final long[] ticks = new long[20_000];
		int count, tickCount;
		long alloc;
	}

	private static Arm[] arms;
	private static int arm;
	private static long switchedNs, lastAlloc;
	private static boolean ticked;

	private AbSwitch() {}

	public static void reset(long now, long allocated) {
		if (!ENABLED) return;
		if (arms == null) arms = new Arm[] {new Arm(), new Arm()};
		for (Arm a : arms) {
			a.count = a.tickCount = 0;
			a.alloc = 0L;
		}
		switchedNs = now;
		lastAlloc = allocated;
	}

	/** A game tick ran in the current frame. */
	public static void tick() {
		ticked = true;
	}

	/** Once per frame, with its length, its render time and the thread's allocation counter. */
	public static void frame(long now, long frameNs, long renderNs, long allocated) {
		if (!ENABLED || arms == null) return;
		Arm a = arms[arm];
		if (now - switchedNs > SETTLE_NS && a.count < a.frames.length) {
			a.frames[a.count] = frameNs;
			a.renders[a.count++] = renderNs;
			a.alloc += allocated - lastAlloc;
			if (ticked && a.tickCount < a.ticks.length) a.ticks[a.tickCount++] = frameNs;
		}
		lastAlloc = allocated;
		ticked = false;
		if (now - switchedNs >= HOLD_NS) {
			flip();
			arm ^= 1;
			switchedNs = System.nanoTime();
		}
	}

	/** Leaves the options as configured. */
	public static void finish() {
		if (ENABLED && arm == 1) {
			flip();
			arm = 0;
		}
	}

	private static void flip() {
		try {
			Object config = Class.forName("com.ephemera.EphemeraCommon").getMethod("config").invoke(null);
			for (String name : FIELDS.split(",")) {
				Field field = config.getClass().getField(name.trim());
				field.setBoolean(config, !field.getBoolean(config));
			}
			Class.forName("com.ephemera.render.gui.GuiFeatures").getMethod("init").invoke(null);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Cannot switch " + FIELDS, e);
		}
	}

	public static Map<String, Object> report() {
		Map<String, Object> out = new LinkedHashMap<>();
		for (int i = 0; i < 2; i++) {
			Arm a = arms[i];
			if (a.count == 0) continue;
			long[] frames = Arrays.copyOf(a.frames, a.count), renders = Arrays.copyOf(a.renders, a.count);
			Arrays.sort(frames);
			Arrays.sort(renders);
			long total = Arrays.stream(frames).sum();
			int worst = Math.max(1, a.count / 100);
			long tail = Arrays.stream(frames, a.count - worst, a.count).sum();
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("frames", a.count);
			row.put("avgFps", round(a.count * 1e9 / total));
			row.put("medianUs", round(frames[a.count / 2] / 1e3));
			row.put("p99Us", round(frames[(int) (a.count * 0.99)] / 1e3));
			long[] ticks = Arrays.copyOf(a.ticks, a.tickCount);
			Arrays.sort(ticks);
			if (ticks.length > 0) {
				row.put("tickFrameMedianUs", round(ticks[ticks.length / 2] / 1e3));
				row.put("tickFrameP90Us", round(ticks[ticks.length * 9 / 10] / 1e3));
			}
			row.put("onePercentLowFps", round(worst * 1e9 / tail));
			row.put("renderMedianUs", round(renders[a.count / 2] / 1e3));
			row.put("renderMeanUs", round(Arrays.stream(renders).sum() / 1e3 / a.count));
			row.put("allocKbPerFrame", round(a.alloc / 1024.0 / a.count));
			out.put(i == 0 ? "configured" : "flipped", row);
		}
		return out;
	}

	private static double round(double v) {
		return Math.round(v * 10.0) / 10.0;
	}
}
