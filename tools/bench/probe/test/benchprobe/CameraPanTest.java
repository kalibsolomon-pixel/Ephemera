package benchprobe;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CameraPanTest {
	@Test
	void cameraChecksTheTurnOnThisFrameIncludingWrappedAngles() {
		var pan = new CameraPan();
		float first = pan.advance(0.1f);
		pan.observe(first - 360.0f);
		float second = pan.advance(0.2f);
		pan.observe(second);
		var aligned = pan.summary(240);
		assertEquals(2, aligned.get("pairedTurns"));
		assertEquals(0f, (float) aligned.get("maxYawErrorDegrees"), 0.00004f);

		pan.advance(0.1f);
		pan.observe(second); // Stale camera despite a fresh turn.
		pan.observe(second); // Render without another input sample.
		var stale = pan.summary(240);
		assertEquals(3, stale.get("scriptedTurns"));
		assertEquals(3, stale.get("pairedTurns"));
		assertEquals(0.18f, (float) stale.get("maxYawErrorDegrees"), 0.00004f);
	}

	@Test
	void eventLimitKeepsTheWorstIntervalsAndCountsAllOverlaps() {
		var pan = new CameraPan();
		long[] frames = new long[40];
		for (int i = 0; i <= frames.length; i++) {
			pan.observe(i);
			pan.interpolation(i, 0);
			pan.renderEnded(0, true);
			if (i > 0) frames[i - 1] = 5_000_000L + i * 1000L;
		}
		var data = pan.lateMotion(240, frames, new long[41], frames, frames.length);
		assertEquals(40, data.get("lateCount"));
		assertEquals(40, data.get("withBoth"));
		var events = (java.util.List<?>) data.get("events");
		assertEquals(32, events.size());
		assertEquals(5.04, ((java.util.Map<?, ?>) events.getFirst()).get("intervalMs"));
		assertEquals(5.009, ((java.util.Map<?, ?>) events.getLast()).get("intervalMs"));
	}

	@Test
	void lateIntervalsUseTheEndingRenderAndKeepTheNextCameraStepSeparate() {
		CameraPan pan = new CameraPan();
		for (int i = 0; i < 4; i++) {
			pan.observe(new float[]{0, 1, 3, 7}[i]);
			pan.interpolation(i / 2, 0.125f * (i % 2));
			pan.renderEnded(i == 0 ? 2_000_000L : 0, i == 2);
		}
		long[] frames = {4_000_000, 9_000_000, 5_000_000};
		long[] render = {100_000, 200_000, 300_000, 400_000};
		long[] complete = {4_000_000, 8_000_000, 6_000_000};
		assertTrue(pan.lateMotion(240, frames, render, complete, 2).isEmpty());
		assertTrue(pan.lateMotion(0, frames, render, complete, 3).isEmpty());
		var data = pan.lateMotion(240, frames, render, complete, 3);
		assertEquals(2, data.get("lateCount"));
		assertEquals(1, data.get("withGc"));
		assertEquals(1, data.get("withTick"));
		var events = (java.util.List<?>) data.get("events");
		var worst = (java.util.Map<?, ?>) events.getFirst();
		assertEquals(15.0, worst.get("endMs"));
		assertEquals(0.3, worst.get("renderMs"));
		assertEquals(8.0, worst.get("completionIntervalMs"));
		assertEquals(true, worst.get("gc"));
		assertEquals(true, worst.get("tick"));
		assertEquals(2f, worst.get("stepDegrees"));
		assertEquals(4f, worst.get("nextStepDegrees"));
		assertFalse(((java.util.Map<?, ?>) events.getLast()).containsKey("nextStepDegrees"));
	}

	@Test
	void interpolationTracksTickWrapsAndMeasuresErrorAgainstTheSameCompletedFrame() {
		CameraPan pan = new CameraPan();
		pan.interpolation(10, 0.875f);
		pan.interpolation(11, 0.0f);
		pan.interpolation(11, 0.0f);
		pan.interpolation(11, 0.25f);
		pan.interpolation(11, 0.125f);
		pan.interpolation(13, 0.125f);
		long[] intervals = {6_250_000, 3_000_000, 12_500_000, 1_000_000, 100_000_000};
		assertTrue(pan.interpolationSummary(intervals, 4).isEmpty());
		var summary = pan.interpolationSummary(intervals, 5);
		assertEquals(1, summary.get("stationarySteps"));
		assertEquals(1, summary.get("reverseSteps"));
		assertEquals(0.0, summary.get("tickP99ErrorMs"));
		assertEquals(7.25, summary.get("normalP99ErrorMs"));
	}

	@Test
	void startsAtTheLastMouseReadAndNeverReusesItAcrossRenders() {
		CameraPan pan = new CameraPan();
		pan.renderStarted(1);
		assertFalse(pan.summary(0).containsKey("mouseSampleToRender"));
		pan.mouseSample(50_000, false);
		pan.mouseSample(100_000, false);
		pan.renderStarted(200_000);
		pan.renderStarted(800_000);
		pan.mouseSample(1_000_000, true);
		pan.renderStarted(4_000_000);
		pan.mouseSample(5_000_000, false);
		pan.renderStarted(5_200_000);
		var timing = (java.util.Map<?, ?>) pan.summary(0).get("mouseSampleToRender");
		assertEquals(3, timing.get("samples"));
		assertEquals(0.2, timing.get("medianMs"));
		assertEquals(3.0, timing.get("p99Ms"));
	}

	@Test
	void separatesInputIntervalsOnTickAndOrdinaryFrames() {
		CameraPan pan = new CameraPan();
		pan.mouseSample(1, false);
		pan.mouseSample(3_000_001, true);
		pan.mouseSample(8_000_001, false);
		var timing = (java.util.Map<?, ?>) pan.summary(250).get("mouseSampleInterval");
		assertEquals(3.0, timing.get("tickMedianMs"));
		assertEquals(5.0, timing.get("normalMedianMs"));
		assertEquals(1.0, timing.get("p99AbsoluteErrorMs"));
	}

	@Test
	void unwrapsYawAndCountsRepeatsAndReversals() {
		CameraPan pan = new CameraPan();
		for (float yaw : new float[]{359, 0, 0, 359, 1}) pan.observe(yaw);
		var report = pan.summary(0);
		assertEquals(1, report.get("cameraStationarySteps"));
		assertEquals(1, report.get("cameraReverseSteps"));
		assertEquals(2.0, report.get("cameraTravelDegrees"));
		assertTrue(pan.matchesFrames(4));
		assertFalse(pan.matchesFrames(5));
	}

	@Test
	void uniformPanTracksRefreshAndDetectsMissingFrames() {
		CameraPan pan = new CameraPan();
		long[] deltas = new long[240];
		Arrays.fill(deltas, 4_166_667L);
		pan.observe(0);
		for (long dt : deltas) pan.observe(pan.advance(dt / 50_000_000f));
		var report = pan.sampleRefresh(deltas, 240);
		assertEquals(0, report.get("repeatedFrames"));
		assertTrue((float) report.get("stepErrorMaxDegrees") < 0.00001f);
		deltas[100] *= 2;
		report = pan.sampleRefresh(deltas, 240);
		assertEquals(8, report.get("repeatedFrames"));
		assertEquals(0.15f, (float) report.get("stepErrorMaxDegrees"), 0.00001f);
	}
}
