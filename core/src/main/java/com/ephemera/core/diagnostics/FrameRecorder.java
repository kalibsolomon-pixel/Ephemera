package com.ephemera.core.diagnostics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Splits every frame of a recording into the sections the game marks, and compares slow frames with the
 * rest. One thread records; {@link #report} is for after that. Nothing is allocated per frame except for the
 * few slowest ones.
 */
public final class FrameRecorder {
	private static final int SECTIONS = 512, DEPTH = 64, WORST = 12, BINS = 2000;
	private static final long SECOND = 1_000_000_000L, LONGEST = 5 * SECOND;
	/** Section for a wait that keeps to the FPS limit. */
	public static final String LIMITER = "frameLimiter";
	/** Section for a wait on the graphics card or the screen. */
	public static final String WAIT = "waitForPicture";
	/** Sections in which the processor waits for the card or the screen, by name. */
	private static final List<String> SWAP = List.of(WAIT, "swapBuffers", "update window", "submit", "present");

	private final String[] names = new String[SECTIONS];
	private final int[] parent = new int[SECTIONS], child = new int[SECTIONS], sibling = new int[SECTIONS];
	private final long[] now = new long[SECTIONS], all = new long[SECTIONS], inSlow = new long[SECTIONS], second = new long[SECTIONS], calls = new long[SECTIONS];
	private final int[] frameCalls = new int[SECTIONS];
	private GpuSample pendingSample;
	private final int[] stack = new int[DEPTH];
	private final long[] started = new long[DEPTH];
	private int sections = 1, depth, skipped;

	private final int[] histogram = new int[BINS];
	private final List<Row> rows = new ArrayList<>();
	private final List<Frame> worst = new ArrayList<>();
	private long frameStart, total, slowTotal, jumps, previous, collections = -1;
	private int frames, slow, withCollection;
	private double usual;
	private long rowTime, rowWorst, allGpuBusy, allGpuLate;
	private int rowFrames, rowSlow, allGpuFrames, allLateFrames;
	private GpuRow rowGpu = new GpuRow();

	private static final class GpuRow {
		long busy, late;
		int samples, lateSamples;

		float busyMs() { return samples == 0 ? -1 : busy / 1e6f / samples; }
		float lateMs() { return lateSamples == 0 ? -1 : late / 1e6f / lateSamples; }
	}

	private record Row(float at, int frames, float seconds, float worstMs, int slow, GpuRow gpu, float[] sections, String extra) {}
	private record Frame(float at, long ns, boolean collected, long[] sections) {}

	public FrameRecorder() {
		names[0] = "frame";
		Arrays.fill(child, -1);
		Arrays.fill(sibling, -1);
		parent[0] = -1;
	}

	/**
	 * A frame starts, which ends the one before. {@code counts} is whether the player is playing; the frame
	 * before is dropped otherwise. {@code gc} is how often Java has collected garbage. Returns whether a
	 * second of play is complete, for {@link #second}.
	 */
	public boolean frame(long time, boolean counts, long gc) {
		long ns = time - frameStart;
		boolean collected = collections >= 0 && gc > collections;
		boolean valid = frameStart != 0L && counts && ns > 0L && ns < LONGEST;
		if (pendingSample != null) {
			pendingSample.row = valid ? rowGpu : null;
			pendingSample = null;
		}
		if (valid) finish(ns, collected);
		else previous = 0L;
		Arrays.fill(now, 0, sections, 0L);
		Arrays.fill(frameCalls, 0, sections, 0);
		depth = skipped = 0;
		frameStart = counts ? time : 0L;
		collections = gc;
		return valid && rowTime >= SECOND;
	}

	private void finish(long ns, boolean collected) {
		now[0] = ns;
		boolean isSlow = usual > 0 && ns > usual * 1.5 && ns > usual + 3e6;
		usual = usual == 0 ? ns : usual + (Math.min(ns, usual * 2) - usual) * 0.05;
		frames++;
		total += ns;
		if (previous != 0L) jumps += Math.abs(ns - previous);
		previous = ns;
		histogram[(int) Math.min(ns / 100_000L, BINS - 1)]++;
		if (collected) withCollection++;
		if (isSlow) {
			slow++;
			slowTotal += ns;
			rowSlow++;
		}
		for (int i = 0; i < sections; i++) {
			calls[i] += frameCalls[i];
			all[i] += now[i];
			second[i] += now[i];
			if (isSlow) inSlow[i] += now[i];
		}
		rowFrames++;
		rowTime += ns;
		rowWorst = Math.max(rowWorst, ns);
		if (worst.size() < WORST || ns > worst.getLast().ns) {
			int at = worst.size();
			while (at > 0 && worst.get(at - 1).ns < ns) at--;
			worst.add(at, new Frame(total / 1e9f, ns, collected, Arrays.copyOf(now, sections)));
			if (worst.size() > WORST) worst.removeLast();
		}
	}

	/** Closes the row of the past second. {@code extra} goes at its end as it is. */
	public void second(String extra) {
		float[] parts = new float[sections];
		for (int i = 0; i < sections; i++) parts[i] = second[i] / 1e6f / rowFrames;
		rows.add(new Row(total / 1e9f, rowFrames, rowTime / 1e9f, rowWorst / 1e6f, rowSlow, rowGpu, parts, extra));
		rowGpu = new GpuRow();
		Arrays.fill(second, 0, sections, 0L);
		rowTime = rowWorst = 0L;
		rowFrames = rowSlow = 0;
	}

	/** One per query slot. The next frame boundary decides whether this frame was gameplay,
	 * even when the GPU results arrive several frames later. */
	public static final class GpuSample {
		private GpuRow row;
		private long submitted;

		public boolean counted() { return row != null; }
		public long submitted() { return submitted; }
	}

	public void submitGpu(GpuSample sample, long time) {
		sample.submitted = time;
		sample.row = null;
		pendingSample = sample;
	}

	/** Attribute delayed timestamps to the second that issued the work. */
	public void gpu(GpuSample sample, long busyNs, long lateNs) {
		if (sample.counted()) gpu(sample.row, busyNs, lateNs);
	}

	public void gpu(long busyNs, long lateNs) {
		gpu(rowGpu, busyNs, lateNs);
	}

	private void gpu(GpuRow row, long busyNs, long lateNs) {
		row.busy += busyNs;
		row.samples++;
		allGpuBusy += busyNs;
		allGpuFrames++;
		if (lateNs < 0L) return;
		row.late += lateNs;
		row.lateSamples++;
		allGpuLate += lateNs;
		allLateFrames++;
	}

	public void enter(String name, long time) {
		if (skipped > 0 || depth == DEPTH) {
			skipped++;
			return;
		}
		int in = depth == 0 ? 0 : stack[depth - 1];
		int last = -1, found = child[in];
		while (found >= 0 && names[found] != name && !names[found].equals(name)) {
			last = found;
			found = sibling[found];
		}
		if (found < 0) {
			if (sections == SECTIONS) {
				skipped++;
				return;
			}
			found = sections++;
			names[found] = name;
			parent[found] = in;
			if (last < 0) child[in] = found;
			else sibling[last] = found;
		}
		frameCalls[found]++;
		stack[depth] = found;
		started[depth++] = time;
	}

	public void exit(long time) {
		if (skipped > 0) skipped--;
		else if (depth > 0) now[stack[--depth]] += time - started[depth];
	}

	public int frames() {
		return frames;
	}

	public float seconds() {
		return total / 1e9f;
	}

	/** Frame time in ms that {@code share} of the frames stay below. */
	double percentile(double share) {
		long wanted = (long) Math.ceil(frames * share);
		int bin = 0;
		for (long seen = histogram[0]; seen < wanted && bin < BINS - 1; ) seen += histogram[++bin];
		return (bin + 1) / 10.0;
	}

	/** Time spent waiting for the FPS limit, or for the graphics card and the screen. A wait inside another counts as what it is. */
	private long waited(boolean limiter) {
		long sum = 0L;
		for (int i = 1; i < sections; i++) {
			long own = all[i];
			for (int c = child[i]; c >= 0; c = sibling[c]) own -= all[c];
			int in = i;
			while (in > 0 && !names[in].equals(LIMITER) && !SWAP.contains(names[in])) in = parent[in];
			if (in > 0 && names[in].equals(LIMITER) == limiter) sum += own;
		}
		return sum;
	}

	/**
	 * What holds the frame rate back most of the time, as far as the times tell. Without VSync, handing over a
	 * picture only takes long while the graphics card or its driver is behind.
	 */
	String limit(boolean vsync) {
		double limiter = waited(true) / (double) total, swap = waited(false) / (double) total;
		double busy = allGpuFrames == 0 ? -1 : allGpuBusy / (double) allGpuFrames / (total / (double) frames);
		if (limiter > 0.08) return "the FPS limit";
		if (busy > 0.85 && (swap > 0.08 || allLateFrames > 0 && allGpuLate / (double) allLateFrames > 2e6)) return "the graphics card";
		if (swap > 0.2 && !vsync) return "the graphics card or its driver";
		if (swap > 0.2) return busy < 0 ? "the graphics card or VSync" : "VSync, or waiting for the screen";
		return "the processor";
	}

	public void report(StringBuilder out, String extraColumns, boolean vsync) {
		if (frames == 0) {
			out.append("No frames were recorded.\n");
			return;
		}
		double mean = total / 1e6 / frames;
		line(out, "%.0f seconds of play, %d frames, %.1f FPS on average", total / 1e9, frames, 1000 / mean);
		line(out, "Frame time: median %.1f ms, 95%% below %.1f, 99%% below %.1f, 99.9%% below %.1f, worst %.1f",
			percentile(0.5), percentile(0.95), percentile(0.99), percentile(0.999), worst.getFirst().ns / 1e6);
		line(out, "Pacing: %.2f ms difference from one frame to the next on average", jumps / 1e6 / Math.max(1, frames - 1));
		line(out, "Slow frames (half as long again as usual): %d, one every %.1f s. Frames with a Java memory cleanup: %d", slow,
			slow == 0 ? 0 : total / 1e9 / slow, withCollection);
		if (allGpuFrames > 0) line(out, "Graphics card: %.1f ms per frame%s (%d frames sampled)", allGpuBusy / 1e6 / allGpuFrames,
			allLateFrames == 0 ? "" : String.format(Locale.ROOT, ", done %.1f ms after the processor", allGpuLate / 1e6 / allLateFrames), allGpuFrames);
		else line(out, "Graphics card: could not be timed");
		line(out, "Held back mostly by: %s", limit(vsync));

		line(out, "%n== Where the time goes (ms per frame) ==");
		line(out, "%8s %6s %8s %7s  section", "usual", "share", "slow", "calls");
		tree(out, 0, 0);

		line(out, "%n== Slowest frames ==");
		for (Frame frame : worst) {
			line(out, "%.1f ms at %.1f s%s", frame.ns / 1e6, frame.at, frame.collected ? ", with a Java memory cleanup" : "");
			slowest(out, frame, 0, 1);
		}

		int[] columns = columns();
		line(out, "%n== Every second (section times in ms per frame) ==");
		StringBuilder head = new StringBuilder(String.format(Locale.ROOT, "%5s %4s %6s %4s %6s %6s", "time", "fps", "worst", "slow", "gpu", "late"));
		for (int c : columns) head.append(String.format(Locale.ROOT, " %" + width(c) + "s", names[c]));
		out.append(head).append(' ').append(extraColumns).append('\n');
		for (Row row : rows) {
			out.append(String.format(Locale.ROOT, "%5.0f %4.0f %6.1f %4d %6.1f %6.1f", row.at, row.frames / row.seconds, row.worstMs, row.slow, row.gpu.busyMs(), row.gpu.lateMs()));
			for (int c : columns) out.append(String.format(Locale.ROOT, " %" + width(c) + ".2f", c < row.sections.length ? row.sections[c] : 0f));
			out.append(' ').append(row.extra).append('\n');
		}
	}

	private int width(int section) {
		return Math.max(6, names[section].length());
	}

	/** The ten sections, on any level, that take the most time by themselves. */
	private int[] columns() {
		long[] own = all.clone();
		for (int i = 1; i < sections; i++) own[parent[i]] -= all[i];
		List<Integer> order = new ArrayList<>();
		for (int i = 1; i < sections; i++) order.add(i);
		order.sort((a, b) -> Long.compare(own[b], own[a]));
		return order.stream().limit(10).mapToInt(Integer::intValue).toArray();
	}

	private void tree(StringBuilder out, int section, int level) {
		int usualFrames = Math.max(1, frames - slow);
		double normal = (all[section] - inSlow[section]) / 1e6 / usualFrames, bad = slow == 0 ? 0 : inSlow[section] / 1e6 / slow;
		if (level > 0 && normal < 0.03 && bad < 0.3) return;
		line(out, "%8.2f %5.1f%% %8.2f %7.1f  %s%s", normal, 100.0 * all[section] / total, bad,
			section == 0 ? 1 : calls[section] / (double) frames, "  ".repeat(level), names[section]);
		long inside = 0L, insideSlow = 0L;
		List<Integer> children = new ArrayList<>();
		for (int c = child[section]; c >= 0; c = sibling[c]) {
			children.add(c);
			inside += all[c];
			insideSlow += inSlow[c];
		}
		if (children.isEmpty()) return;
		children.sort((a, b) -> Long.compare(all[b], all[a]));
		for (int c : children) tree(out, c, level + 1);
		long rest = all[section] - inside, restSlow = inSlow[section] - insideSlow;
		double restUsual = (rest - restSlow) / 1e6 / usualFrames;
		if (restUsual >= 0.05 || slow > 0 && restSlow / 1e6 / slow >= 0.3) {
			line(out, "%8.2f %5.1f%% %8.2f %7s  %s(rest of %s)", restUsual, 100.0 * rest / total, slow == 0 ? 0 : restSlow / 1e6 / slow, "",
				"  ".repeat(level + 1), names[section]);
		}
	}

	/** The parts of a slow frame that took at least a tenth of it, each with what it usually takes. */
	private void slowest(StringBuilder out, Frame frame, int section, int level) {
		List<Integer> children = new ArrayList<>();
		for (int c = child[section]; c >= 0; c = sibling[c]) if (c < frame.sections.length && frame.sections[c] * 10 >= frame.ns) children.add(c);
		children.sort((a, b) -> Long.compare(frame.sections[b], frame.sections[a]));
		for (int c : children) {
			line(out, "%s%.1f ms %s (usually %.2f)", "  ".repeat(level), frame.sections[c] / 1e6, names[c],
				(all[c] - inSlow[c]) / 1e6 / Math.max(1, frames - slow));
			slowest(out, frame, c, level + 1);
		}
	}

	private static void line(StringBuilder out, String format, Object... values) {
		out.append(String.format(Locale.ROOT, format, values)).append('\n');
	}
}
