package benchprobe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.PriorityQueue;

/** Actual camera steps during a steady pan at 20 TPS. Display intervals are measured separately. */
final class CameraPan {
	private static final double DEGREES_PER_SECOND = 36.0;
	private final float[] steps = new float[1_000_000];
	private final long[] inputIntervals = new long[steps.length];
	private final long[] inputAge = new long[steps.length + 1];
	private int completions;
	private long lastCompletion;
	private static final int ACQUIRE_MARKS = 6;
	private static final int MARKS = ACQUIRE_MARKS + 5;
	private final int[] offsets = new int[MARKS * steps.length];
	private static final int TAIL_MARKS = 4;
	private final int[] tailOffsets = new int[TAIL_MARKS * inputAge.length];

	// Offsets are relative to the preceding frame completion. Only report complete,
	// ordered sequences. Duplicate or missing hooks must not shift subsequent frames.
	void mark(int phase, long nowNs) {
		if (completions <= 0 || completions > steps.length) return;
		long offset = nowNs - lastCompletion;
		int slot = (completions - 1) * MARKS + phase;
		offsets[slot] = offsets[slot] == 0 && offset > 0 && offset <= Integer.MAX_VALUE ? (int) offset : -1;
	}

	void markTail(int phase, long nowNs) {
		// The first frame has no preceding completion. Use its own input timestamp.
		if (completions < 0 || completions >= inputAge.length || renderEnds != completions + 1) return;
		long offset = nowNs - lastInput;
		int slot = completions * TAIL_MARKS + phase;
		tailOffsets[slot] = tailOffsets[slot] == 0 && offset > 0 && offset <= Integer.MAX_VALUE ? (int) offset : -1;
	}

	private void addTail(Map<String, Object> row, String key, int frame, long duration) {
		int base = frame * TAIL_MARKS;
		long renderEnd = inputAge[frame] - duration;
		int submit = tailOffsets[base], submitted = tailOffsets[base + 1];
		int present = tailOffsets[base + 2], presented = tailOffsets[base + 3];
		if (submit <= 0 || submit < renderEnd || submitted < submit || present < submitted
				|| presented < present || presented > inputAge[frame]) return;
		row.put(key, Map.of("beforeSubmitMs", (submit - renderEnd) / 1e6,
			"submitMs", (submitted - submit) / 1e6, "submitToPresentMs", (present - submitted) / 1e6,
			"presentMs", (presented - present) / 1e6, "afterPresentMs", (inputAge[frame] - presented) / 1e6));
	}

	private void addFramePhases(Map<String, Object> row, int i, long input, long render) {
		int base = i * MARKS;
		// Mouse handling can precede or follow acquisition. Validate the two
		// timelines independently so one unavailable hook cannot hide the other.
		addInputPreparation(row, base + ACQUIRE_MARKS, input, render);
		int previous = 0;
		for (int j = 0; j < ACQUIRE_MARKS; j++) {
			int mark = offsets[base + j];
			if (mark <= 0 || mark < previous || mark > render) return;
			previous = mark;
		}
		int poll = offsets[base], tick = offsets[base + 1], clock = offsets[base + 2];
		int sound = offsets[base + 3], acquire = offsets[base + 4], ready = offsets[base + 5];
		if (input < sound || (input > acquire && input < ready)) return;
		row.put("completionToPollMs", poll / 1e6);
		row.put("pollToTickHeadMs", (tick - poll) / 1e6);
		row.put("tickHeadToGameClockMs", (clock - tick) / 1e6);
		row.put("gameClockToSoundEndMs", (sound - clock) / 1e6);
		row.put("soundEndToAcquireMs", (acquire - sound) / 1e6);
		row.put("acquireMs", (ready - acquire) / 1e6);
		row.put("acquireEndToRenderMs", (render - ready) / 1e6);
		row.put("inputAfterAcquire", input >= ready);
	}

	private void addInputPreparation(Map<String, Object> row, int base, long input, long render) {
		int mouseEnd = offsets[base], extract = offsets[base + 1], level = offsets[base + 2];
		int levelEnd = offsets[base + 3], extracted = offsets[base + 4];
		if (mouseEnd <= 0 || mouseEnd < input || extract < mouseEnd || level < extract
				|| levelEnd < level || extracted < levelEnd || extracted > render) return;
		row.put("inputPreparation", Map.of("mouseMs", (mouseEnd - input) / 1e6,
			"mouseToExtractMs", (extract - mouseEnd) / 1e6, "extractToLevelMs", (level - extract) / 1e6,
			"levelMs", (levelEnd - level) / 1e6, "levelToExtractEndMs", (extracted - levelEnd) / 1e6,
			"extractEndToRenderMs", (render - extracted) / 1e6));
	}

	private final long[] sampleToRender = new long[steps.length];
	private int renderSamples;
	private boolean pendingSample;
	private final boolean[] tickFrames = new boolean[steps.length];
	private final long[] interpolationNs = new long[steps.length];
	private final boolean[] crossedTick = new boolean[steps.length];
	private int interpolationCount;
	private int previousTick;
	private long previousTimeNs;
	private boolean haveTime;
	private int inputCount;
	private long lastInput;
	private int count;
	private double angle;
	private int turns;
	private int matchedTurns;
	private int observations;
	private float worstYawError;
	private float previous;
	private boolean initialized;
	private boolean truncated;
	private final boolean[] gcIntervals = new boolean[steps.length];
	private int renderEnds;
	private long firstEndNs;

	void renderEnded(long sceneOffsetNs, boolean gc) {
		if (renderEnds == 0) firstEndNs = sceneOffsetNs;
		else if (renderEnds <= gcIntervals.length) gcIntervals[renderEnds - 1] = gc;
		renderEnds++;
	}

	static long lateThresholdNs(int fpsCap) {
		return fpsCap > 0 ? Math.round((1e9 / fpsCap) * 1.15) : 0L;
	}

	/** Match render-end intervals to the render that ended each one. Run only after measurement. */
	Map<String, Object> lateMotion(int fpsCap, long[] frames, long[] render, long[] complete, int n) {
		if (fpsCap <= 0 || !matchesFrames(n) || interpolationCount != n || renderEnds != n + 1
			|| frames.length < n || complete.length < n || render.length <= n) return Map.of();
		long threshold = lateThresholdNs(fpsCap);
		int late = 0, gc = 0, ticks = 0, both = 0;
		record Event(int index, long endNs) {}
		var order = Comparator.comparingLong((Event e) -> frames[e.index()]).thenComparingInt(Event::index);
		var worst = new PriorityQueue<>(order);
		long end = firstEndNs;
		for (int i = 0; i < n; i++) {
			end += frames[i];
			if (frames[i] <= threshold) continue;
			late++;
			if (gcIntervals[i]) gc++;
			if (crossedTick[i]) ticks++;
			if (gcIntervals[i] && crossedTick[i]) both++;
			worst.add(new Event(i, end));
			if (worst.size() > 32) worst.remove();
		}
		var events = new ArrayList<Map<String, Object>>(worst.size());
		for (Event e : worst.stream().sorted(order.reversed()).toList()) {
			int i = e.index();
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("endMs", e.endNs() / 1e6);
			row.put("intervalMs", frames[i] / 1e6);
			row.put("renderMs", render[i + 1] / 1e6);
			row.put("completionIntervalMs", complete[i] / 1e6);
			if (inputCount == n && completions == n + 1 && renderSamples == completions) {
				// A render-end interval starts before the preceding frame's present.
				// Require both measured intervals to close exactly before assigning time.
				long previousTail = inputAge[i] - sampleToRender[i] - render[i];
				long beforeInput = inputIntervals[i] - inputAge[i];
				long beforeRender = sampleToRender[i + 1];
				long tail = inputAge[i + 1] - beforeRender - render[i + 1];
				if (previousTail >= 0 && beforeInput >= 0 && tail >= 0
						&& previousTail + beforeInput + beforeRender + render[i + 1] == frames[i]
						&& beforeInput + inputAge[i + 1] == complete[i]) {
					row.put("previousRenderEndToCompletionMs", previousTail / 1e6);
					row.put("completionToInputMs", beforeInput / 1e6);
					row.put("inputToRenderMs", beforeRender / 1e6);
					row.put("renderEndToCompletionMs", tail / 1e6);
					addTail(row, "previousFrameTail", i, previousTail);
					addTail(row, "frameTail", i + 1, tail);
					addFramePhases(row, i, beforeInput, beforeInput + beforeRender);
				}
			}
			row.put("interpolationMs", interpolationNs[i] / 1e6);
			row.put("gc", gcIntervals[i]);
			row.put("tick", crossedTick[i]);
			row.put("stepDegrees", steps[i]);
			if (i + 1 < n) {
				row.put("nextStepDegrees", steps[i + 1]);
				row.put("nextInterpolationMs", interpolationNs[i + 1] / 1e6);
			}
			events.add(row);
		}
		return Map.of("lateCount", late, "withGc", gc, "withTick", ticks, "withBoth", both, "events", events);
	}

	float advance(float deltaTicks) {
		turns++;
		angle = (angle + deltaTicks * (DEGREES_PER_SECOND / 20.0)) % 360.0;
		return (float) angle;
	}

	// Tracking and fine adjustments interspersed with rapid, alternating flicks.
	static int trackingX(double seconds) {
		double wave = Math.sin(seconds * Math.PI * 2);
		return (int) Math.round(120 * wave + 710 * Math.pow(wave, 15) + 10 * Math.sin(37 * seconds));
	}

	void observe(float yaw) {
		observations++;
		if (turns == observations) {
			float error = Math.abs((yaw - (float) angle) % 360.0f);
			worstYawError = Math.max(worstYawError, Math.min(error, 360.0f - error));
			matchedTurns++;
		}
		if (initialized) {
			float step = yaw - previous;
			if (step < -180.0f) step += 360.0f;
			if (step > 180.0f) step -= 360.0f;
			if (count < steps.length) steps[count++] = step;
			else truncated = true;
		}
		previous = yaw;
		initialized = true;
	}

	boolean matchesFrames(int frames) {
		return count > 0 && !truncated && frames == count;
	}

	// The scripted yaw uses deltaTicks. Moving entities instead use the actual partial
	// tick, which may include a render-only adjustment after a slow simulation tick.
	void interpolation(int tick, float partial) {
		long time = tick * 50_000_000L + Math.round(partial * 50_000_000.0);
		if (haveTime) {
			if (interpolationCount < interpolationNs.length) {
				interpolationNs[interpolationCount] = time - previousTimeNs;
				crossedTick[interpolationCount] = tick != previousTick;
			}
			interpolationCount++;
		}
		haveTime = true;
		previousTick = tick;
		previousTimeNs = time;
	}

	Map<String, Object> interpolationSummary(long[] completionNs, int samples) {
		if (samples <= 0 || samples != interpolationCount || samples > interpolationNs.length
				|| samples > completionNs.length) return Map.of();
		long[] tick = new long[samples], normal = new long[samples];
		int t = 0, n = 0, stationary = 0, reversed = 0;
		for (int i = 0; i < samples; i++) {
			long step = interpolationNs[i];
			if (step == 0) stationary++;
			if (step < 0) reversed++;
			long error = Math.abs(step - completionNs[i]);
			if (crossedTick[i]) tick[t++] = error;
			else normal[n++] = error;
		}
		Arrays.sort(tick, 0, t);
		Arrays.sort(normal, 0, n);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("tickSamples", t);
		out.put("normalSamples", n);
		out.put("stationarySteps", stationary);
		out.put("reverseSteps", reversed);
		if (t > 0) out.put("tickP99ErrorMs", tick[(int) Math.ceil(0.99 * t) - 1] / 1e6);
		if (n > 0) out.put("normalP99ErrorMs", normal[(int) Math.ceil(0.99 * n) - 1] / 1e6);
		return out;
	}

	/** Times when the game consumes input. Never reads mouse coordinates or device data. */
	void mouseSample(long nowNs, boolean ticked) {
		if (lastInput != 0 && inputCount < inputIntervals.length) {
			inputIntervals[inputCount] = nowNs - lastInput;
			tickFrames[inputCount++] = ticked;
		}
		lastInput = nowNs;
		pendingSample = true;
	}

	void renderStarted(long nowNs) {
		if (pendingSample && renderSamples < sampleToRender.length && nowNs >= lastInput) {
			sampleToRender[renderSamples++] = nowNs - lastInput;
		}
		pendingSample = false;
	}

	/** Require exactly one mouse read per completed frame. Never pair across a missing read. */
	void frameComplete(long nowNs) {
		if (completions < 0 || completions != inputCount || lastInput == 0 || nowNs < lastInput) {
			completions = -1;
			return;
		}
		inputAge[completions++] = nowNs - lastInput;
		lastCompletion = nowNs;
	}

	private Map<String, Object> inputAgeSummary() {
		long[] tick = new long[inputCount], normal = new long[inputCount], changes = new long[inputCount];
		int t = 0, n = 0;
		for (int i = 0; i < inputCount; i++) {
			long age = inputAge[i + 1];
			if (tickFrames[i]) tick[t++] = age;
			else normal[n++] = age;
			changes[i] = Math.abs(age - inputAge[i]);
		}
		Arrays.sort(tick, 0, t);
		Arrays.sort(normal, 0, n);
		Arrays.sort(changes);
		long[] ages = Arrays.copyOfRange(inputAge, 1, inputCount + 1);
		Arrays.sort(ages);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("medianMs", ages[inputCount / 2] / 1e6);
		out.put("p99Ms", ages[(int) Math.ceil(inputCount * .99) - 1] / 1e6);
		out.put("tickSamples", t);
		out.put("normalSamples", n);
		if (t > 0) out.put("tickMedianMs", tick[t / 2] / 1e6);
		if (n > 0) out.put("normalMedianMs", normal[n / 2] / 1e6);
		out.put("p99ChangeMs", changes[(int) Math.ceil(inputCount * .99) - 1] / 1e6);
		return out;
	}

	private Map<String, Object> inputTiming(int fpsCap) {
		long[] tick = new long[inputCount];
		long[] normal = new long[inputCount];
		int t = 0, n = 0;
		for (int i = 0; i < inputCount; i++) {
			if (tickFrames[i]) tick[t++] = inputIntervals[i];
			else normal[n++] = inputIntervals[i];
		}
		Arrays.sort(tick, 0, t);
		Arrays.sort(normal, 0, n);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("samples", inputCount);
		if (t > 0) out.put("tickMedianMs", tick[t / 2] / 1e6);
		if (n > 0) out.put("normalMedianMs", normal[n / 2] / 1e6);
		if (fpsCap > 0 && inputCount > 0) {
			long period = Math.round(1e9 / fpsCap);
			long[] errors = new long[inputCount];
			for (int i = 0; i < inputCount; i++) errors[i] = Math.abs(inputIntervals[i] - period);
			Arrays.sort(errors);
			out.put("p99AbsoluteErrorMs", errors[(int) Math.ceil(inputCount * 0.99) - 1] / 1e6);
		}
		return out;
	}

	/**
	 * Sample the most recent completed frame's camera angle at eight possible fixed-refresh phases.
	 * This models sampling jitter only. GPU queues, tearing, VRR and actual scanout are unknown.
	 * Work runs after measurement so it cannot affect the measured allocation rate or frame times.
	 */
	Map<String, Object> sampleRefresh(long[] deltasNs, int hz) {
		final int phases = 8;
		if (hz <= 0 || hz > 2000 || count == 0 || count > deltasNs.length) return Map.of();
		long duration = 0;
		for (int i = 0; i < count; i++) duration += deltasNs[i];
		double period = 1e9 / hz;
		int intervals = (int) Math.floor(duration / period) - 1;
		if (intervals < 1 || intervals > 1_000_000) return Map.of();
		float[] errors = new float[phases * intervals];
		int repeats = 0;
		int samples = 0;
		for (int p = 0; p < phases; p++) {
			int frame = 0;
			long time = 0;
			for (int i = 0; i <= intervals; i++) {
				double sampleTime = (i + (p + 0.5) / phases) * period;
				int previousFrame = frame;
				double travel = 0.0;
				while (frame < count && time + deltasNs[frame] <= sampleTime) {
					time += deltasNs[frame];
					travel += steps[frame++];
				}
				if (i == 0) continue;
				if (previousFrame == frame) repeats++;
				errors[samples++] = (float) Math.abs(travel - DEGREES_PER_SECOND / hz);
			}
		}
		Arrays.sort(errors);
		return Map.of("hz", hz, "phases", phases, "samples", samples,
			"repeatedFrames", repeats, "stepErrorP99Degrees", errors[(int) Math.ceil(samples * 0.99) - 1],
			"stepErrorMaxDegrees", errors[samples - 1]);
	}

	Map<String, Object> summary(int fpsCap) {
		return summary(fpsCap, true);
	}

	Map<String, Object> summary(int fpsCap, boolean steadyPan) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("cameraSteps", count);
		out.put("scriptedTurns", turns);
		out.put("pairedTurns", matchedTurns);
		if (matchedTurns > 0) out.put("maxYawErrorDegrees", worstYawError);
		out.put("cameraTruncated", truncated);
		out.put("mouseSampleInterval", inputTiming(fpsCap));
		if (inputCount > 0 && completions == inputCount + 1 && renderSamples == completions) {
			out.put("mouseSampleToCompletion", inputAgeSummary());
		}
		if (renderSamples > 0) {
			long[] sorted = Arrays.copyOf(sampleToRender, renderSamples);
			Arrays.sort(sorted);
			out.put("mouseSampleToRender", Map.of("samples", renderSamples,
				"medianMs", sorted[renderSamples / 2] / 1e6,
				"p99Ms", sorted[(int) Math.ceil(renderSamples * 0.99) - 1] / 1e6));
		}
		if (count == 0) return out;
		double sum = 0, distance = 0;
		int lastSign = 0, changes = 0;
		int duplicates = 0;
		int reversals = 0;
		for (int i = 0; i < count; i++) {
			sum += steps[i];
			distance += Math.abs(steps[i]);
			int sign = (int) Math.signum(steps[i]);
			if (sign != 0) {
				if (lastSign != 0 && sign != lastSign) changes++;
				lastSign = sign;
			}
			if (steps[i] == 0) duplicates++;
			if (steps[i] < 0) reversals++;
		}
		out.put("cameraStationarySteps", duplicates);
		out.put("cameraReverseSteps", reversals);
		out.put("cameraTravelDegrees", sum);
		out.put("cameraDistanceDegrees", distance);
		out.put("cameraDirectionChanges", changes);
		if (!steadyPan) return out;
		double reference = fpsCap > 0 ? DEGREES_PER_SECOND / fpsCap : sum / count;
		out.put("cameraReference", fpsCap > 0 ? "fpsCap" : "mean");
		out.put("cameraReferenceDegrees", reference);
		float[] errors = new float[count];
		for (int i = 0; i < count; i++) errors[i] = (float) Math.abs(steps[i] - reference);
		Arrays.sort(errors);
		out.put("cameraStepErrorP99Degrees", errors[(int) Math.ceil(0.99 * count) - 1]);
		out.put("cameraStepErrorMaxDegrees", errors[count - 1]);
		return out;
	}
}
