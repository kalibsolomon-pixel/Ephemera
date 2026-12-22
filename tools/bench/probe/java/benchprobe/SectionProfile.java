package benchprobe;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.profiling.metrics.MetricCategory;

/**
 * Time per vanilla profiler section on the render thread ({@code -Dephemera.bench.sections=true}),
 * split into frames that ran a game tick and frames that did not. Frames without a tick that took
 * longer than {@code ephemera.bench.slowUs} are counted apart. Not for frame-rate runs.
 */
public final class SectionProfile implements ProfilerFiller {
	public static final boolean ENABLED = Boolean.getBoolean("ephemera.bench.sections");
	private static final SectionProfile INSTANCE = new SectionProfile();

	/** Totals of one section: [plain frames, tick frames, slow plain frames] in ns. */
	private static final Map<String, long[]> TOTALS = new HashMap<>();
	private static final Map<String, Map<String, String>> PATHS = new HashMap<>();
	private static final long[] FRAMES = new long[3];
	private static final long SLOW_NS = Long.getLong("ephemera.bench.slowUs", 800L) * 1000L;

	private final ArrayDeque<String> path = new ArrayDeque<>();
	private final long[] starts = new long[256];
	private final Map<String, long[]> frame = new HashMap<>();
	private boolean ticked;
	private boolean open;
	private long frameStart;

	private SectionProfile() {}

	/** Installed as the game's own frame profiler. */
	public static ProfilerFiller begin() {
		INSTANCE.path.clear();
		INSTANCE.path.push("");
		INSTANCE.ticked = false;
		INSTANCE.open = true;
		INSTANCE.frameStart = System.nanoTime();
		return INSTANCE;
	}

	public static void end() {
		SectionProfile p = INSTANCE;
		if (!ENABLED || !p.open) return;
		long whole = System.nanoTime() - p.frameStart;
		int kind = p.ticked ? 1 : whole > SLOW_NS ? 2 : 0;
		p.open = false;
		FRAMES[kind]++;
		TOTALS.computeIfAbsent("(frame)", k -> new long[3])[kind] += whole;
		p.frame.forEach((name, ns) -> {
			if (ns[0] != 0L) {
				TOTALS.computeIfAbsent(name, k -> new long[3])[kind] += ns[0];
				ns[0] = 0L;
			}
		});
	}

	public static void reset() {
		TOTALS.clear();
		FRAMES[0] = FRAMES[1] = FRAMES[2] = 0L;
	}

	/** Microseconds per frame: section -> [plain frame, tick frame, slow plain frame], largest difference first. */
	public static Map<String, Object> report() {
		Map<String, Object> out = new LinkedHashMap<>();
		double plain = 1e3 * Math.max(1L, FRAMES[0]), tick = 1e3 * Math.max(1L, FRAMES[1]), slow = 1e3 * Math.max(1L, FRAMES[2]);
		out.put("(frames)", FRAMES.clone());
		TOTALS.entrySet().stream()
			.sorted((a, b) -> Double.compare(b.getValue()[1] / tick - b.getValue()[0] / plain, a.getValue()[1] / tick - a.getValue()[0] / plain))
			.limit(400)
			.forEach(e -> out.put(e.getKey(), new double[] {
				Math.round(e.getValue()[0] / plain * 10) / 10.0, Math.round(e.getValue()[1] / tick * 10) / 10.0,
				Math.round(e.getValue()[2] / slow * 10) / 10.0}));
		return out;
	}

	@Override
	public void push(String name) {
		String parent = path.peek();
		String full = PATHS.computeIfAbsent(parent, k -> new HashMap<>()).computeIfAbsent(name, n -> parent + "/" + n);
		path.push(full);
		starts[Math.min(255, path.size())] = System.nanoTime();
	}

	@Override
	public void push(Supplier<String> name) {
		push(name.get());
	}

	@Override
	public void pop() {
		if (path.size() <= 1) return;
		long ns = System.nanoTime() - starts[Math.min(255, path.size())];
		frame.computeIfAbsent(path.pop(), k -> new long[1])[0] += ns;
	}

	@Override
	public void popPush(String name) {
		pop();
		push(name);
	}

	@Override
	public void popPush(Supplier<String> name) {
		pop();
		push(name.get());
	}

	@Override
	public void incrementCounter(String name, int by) {
		if ("clientTick".equals(name)) ticked = true;
	}

	@Override
	public void incrementCounter(Supplier<String> name, int by) {}

	@Override
	public void startTick() {}

	@Override
	public void endTick() {}

	@Override
	public void markForCharting(MetricCategory category) {}
}
