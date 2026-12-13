package benchprobe;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** Actual camera steps during a steady pan at 20 TPS. Display intervals are measured separately. */
final class CameraPan {
	private static final double DEGREES_PER_SECOND = 36.0;
	private final float[] steps = new float[200_000];
	private final long[] inputIntervals = new long[steps.length];
	private final long[] sampleToRender = new long[steps.length];
	private int renderSamples;
	private boolean pendingSample;
	private final boolean[] tickFrames = new boolean[steps.length];
	private int inputCount;
	private long lastInput;
	private int count;
	private double angle;
	private float previous;
	private boolean initialized;
	private boolean truncated;

	float advance(float deltaTicks) {
		angle = (angle + deltaTicks * (DEGREES_PER_SECOND / 20.0)) % 360.0;
		return (float) angle;
	}

	void observe(float yaw) {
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
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("cameraSteps", count);
		out.put("cameraTruncated", truncated);
		out.put("mouseSampleInterval", inputTiming(fpsCap));
		if (renderSamples > 0) {
			Arrays.sort(sampleToRender, 0, renderSamples);
			out.put("mouseSampleToRender", Map.of("samples", renderSamples,
				"medianMs", sampleToRender[renderSamples / 2] / 1e6,
				"p99Ms", sampleToRender[(int) Math.ceil(renderSamples * 0.99) - 1] / 1e6));
		}
		if (count == 0) return out;
		double sum = 0;
		int duplicates = 0;
		int reversals = 0;
		for (int i = 0; i < count; i++) {
			sum += steps[i];
			if (steps[i] == 0) duplicates++;
			if (steps[i] < 0) reversals++;
		}
		out.put("cameraStationarySteps", duplicates);
		out.put("cameraReverseSteps", reversals);
		out.put("cameraTravelDegrees", sum);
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
