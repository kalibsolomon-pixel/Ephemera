package benchprobe;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CameraPanTest {
	@Test
	void trackingIncludesFlicksAndReversalsWithoutScoringThemAsPanErrors() {
		for (int hz : new int[]{125, 1000, 8000}) {
			var pan = new CameraPan();
			for (int sample = 0; sample <= hz; sample++) {
				pan.observe(CameraPan.trackingX((double) sample / hz) * .15f);
			}
			var summary = pan.summary(240, false);
			assertTrue((double) summary.get("cameraDistanceDegrees") > 450);
			assertTrue((int) summary.get("cameraDirectionChanges") >= 2);
			assertFalse(summary.containsKey("cameraStepErrorP99Degrees"));
		}
	}

	@Test
	void lateInputSeparatesMouseWorkFromWorldExtractionAndPendingTasks() {
		for (int invalid = 0; invalid <= 4; invalid++) {
			var pan = new CameraPan();
			pan.mouseSample(1_000_000L, false);
			pan.renderStarted(2_000_000L);
			pan.observe(0);
			pan.interpolation(0, 0);
			pan.renderEnded(3_000_000L, false);
			pan.frameComplete(4_000_000L);
			for (int j = 0; j < 6; j++) pan.mark(j, 4_100_000L + 100_000L * j);
			pan.mouseSample(5_000_000L, false);
			pan.mark(6, invalid == 1 ? 4_900_000L : 5_020_000L);
			pan.mark(7, 5_120_000L);
			if (invalid != 2) pan.mark(8, 5_150_000L);
			pan.mark(9, 9_450_000L);
			if (invalid == 3) pan.mark(9, 9_460_000L);
			pan.mark(10, invalid == 4 ? 9_800_000L : 9_500_000L);
			pan.renderStarted(9_698_600L);
			pan.observe(1);
			pan.interpolation(0, 0.15f);
			pan.renderEnded(10_155_400L, false);
			pan.frameComplete(10_662_800L);
			var data = pan.lateMotion(240, new long[]{7_155_400}, new long[]{1_000_000, 456_800},
				new long[]{6_662_800}, 1);
			var event = (java.util.Map<?, ?>) ((java.util.List<?>) data.get("events")).getFirst();
			assertEquals(4.6986, event.get("inputToRenderMs"));
			assertEquals(true, event.get("inputAfterAcquire"));
			if (invalid != 0) {
				assertFalse(event.containsKey("inputPreparation"));
				continue;
			}
			assertEquals(java.util.Map.of("mouseMs", 0.02, "mouseToExtractMs", 0.1,
				"extractToLevelMs", 0.03, "levelMs", 4.3, "levelToExtractEndMs", 0.05,
				"extractEndToRenderMs", 0.1986), event.get("inputPreparation"));
		}
	}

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
		assertEquals(6.25, worst.get("nextInterpolationMs"));
		assertFalse(((java.util.Map<?, ?>) events.getLast()).containsKey("nextInterpolationMs"));
		assertFalse(((java.util.Map<?, ?>) events.getLast()).containsKey("nextStepDegrees"));
	}

	@Test
	void acquisitionIsTimedOnEitherSideOfInputAndAmbiguousMarkersAreOmitted() {
		for (int path = 0; path < 4; path++) {
			var pan = new CameraPan();
			pan.mouseSample(1_000_000L, false);
			pan.renderStarted(2_000_000L);
			pan.observe(0);
			pan.interpolation(0, 0);
			pan.renderEnded(3_000_000L, false);
			pan.frameComplete(4_000_000L);
			for (int j = 0; j < 4; j++) pan.mark(j, 4_100_000L + 100_000L * j);
			if (path == 0) {
				pan.mouseSample(4_500_000L, false);
				pan.mark(6, 4_520_000L);
			}
			if (path != 2) pan.mark(4, 4_600_000L);
			if (path == 3) pan.mark(4, 4_650_000L);
			pan.mark(5, 9_600_000L);
			if (path != 0) {
				pan.mouseSample(9_800_000L, false);
				pan.mark(6, 9_820_000L);
			}
			for (int j = 7; j <= 10; j++) pan.mark(j, 9_850_000L + (j - 7) * 40_000L);
			pan.renderStarted(10_000_000L);
			pan.observe(1);
			pan.interpolation(0, 0.16f);
			pan.renderEnded(11_000_000L, false);
			pan.frameComplete(12_000_000L);
			var data = pan.lateMotion(240, new long[]{8_000_000}, new long[]{1_000_000, 1_000_000},
				new long[]{8_000_000}, 1);
			var event = (java.util.Map<?, ?>) ((java.util.List<?>) data.get("events")).getFirst();
			assertEquals(path == 0 ? 0.5 : 5.8, event.get("completionToInputMs"));
			var prep = (java.util.Map<?, ?>) event.get("inputPreparation");
			assertEquals(0.02, prep.get("mouseMs"));
			assertEquals(path == 0 ? 5.33 : 0.03, prep.get("mouseToExtractMs"));
			if (path >= 2) {
				assertFalse(event.containsKey("acquireMs"));
			} else {
				assertEquals(path == 1, event.get("inputAfterAcquire"));
				assertEquals(5.0, event.get("acquireMs"));
				assertEquals(0.4, event.get("acquireEndToRenderMs"));
				assertEquals(0.1, event.get("tickHeadToGameClockMs"));
			}
		}
	}

	@Test
	void submitAndPresentBelongToTheirOwnFrameEvenWhenTheNextIntervalIsLate() {
		for (int invalid = 0; invalid <= 4; invalid++) {
			var pan = new CameraPan();
			for (int i = 0; i < 2; i++) {
				long start = i == 0 ? 1_000_000L : 15_000_000L;
				pan.mouseSample(start, false);
				pan.renderStarted(start + 500_000L);
				pan.observe(i);
				pan.interpolation(0, i * 0.28f);
				pan.renderEnded(start + 1_000_000L, false);
				pan.markTail(0, start + (i == 0 && invalid == 4 ? 900_000L : 1_100_000L));
				if (i != 0 || invalid != 1) pan.markTail(1, start + 1_400_000L);
				if (i == 0 && invalid == 2) pan.markTail(1, start + 1_450_000L);
				pan.markTail(2, start + (i == 0 && invalid == 3 ? 1_200_000L : 1_500_000L));
				pan.markTail(3, start + (i == 0 ? 12_500_000L : 1_750_000L));
				pan.frameComplete(start + (i == 0 ? 13_000_000L : 2_000_000L));
			}
			var data = pan.lateMotion(240, new long[]{14_000_000}, new long[]{500_000, 500_000},
				new long[]{3_000_000}, 1);
			var event = (java.util.Map<?, ?>) ((java.util.List<?>) data.get("events")).getFirst();
			assertEquals(12.0, event.get("previousRenderEndToCompletionMs"));
			assertEquals(0.25, ((java.util.Map<?, ?>) event.get("frameTail")).get("presentMs"));
			if (invalid == 0) {
				var tail = (java.util.Map<?, ?>) event.get("previousFrameTail");
				assertEquals(0.1, tail.get("beforeSubmitMs"));
				assertEquals(0.3, tail.get("submitMs"));
				assertEquals(0.1, tail.get("submitToPresentMs"));
				assertEquals(11.0, tail.get("presentMs"));
				assertEquals(0.5, tail.get("afterPresentMs"));
			} else {
				assertFalse(event.containsKey("previousFrameTail"));
			}
		}
	}

	@Test
	void stalledFramesKeepThePreviousPresentSeparateFromTheCurrentRender() {
		var pan = new CameraPan();
		// First frame ends rendering at 4 ms, but present only returns at 13 ms.
		for (int i = 0; i < 2; i++) {
			pan.mouseSample(i == 0 ? 1_000_000L : 14_000_000L, false);
			pan.renderStarted(i == 0 ? 3_000_000L : 14_500_000L);
			pan.observe(i);
			pan.interpolation(0, i * 0.22f);
			pan.renderEnded(i == 0 ? 4_000_000L : 15_000_000L, false);
			pan.frameComplete(i == 0 ? 13_000_000L : 15_250_000L);
		}
		pan.summary(0);
		long[] frames = {11_000_000L}, render = {1_000_000L, 500_000L}, complete = {2_250_000L};
		var data = pan.lateMotion(240, frames, render, complete, 1);
		var event = (java.util.Map<?, ?>) ((java.util.List<?>) data.get("events")).getFirst();
		assertEquals(9.0, event.get("previousRenderEndToCompletionMs"));
		assertEquals(1.0, event.get("completionToInputMs"));
		assertEquals(0.5, event.get("inputToRenderMs"));
		assertEquals(0.5, event.get("renderMs"));
		assertEquals(0.25, event.get("renderEndToCompletionMs"));
		complete[0]++;
		data = pan.lateMotion(240, frames, render, complete, 1);
		event = (java.util.Map<?, ?>) ((java.util.List<?>) data.get("events")).getFirst();
		assertFalse(event.containsKey("inputToRenderMs"));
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
	void inputAgeSeparatesLongTicksFromLateDelivery() {
		CameraPan pan = new CameraPan();
		long now = 1;
		for (int i = 0; i < 5; i++) {
			boolean tick = i == 2;
			now += tick ? 2_000_000 : 500_000;
			pan.mouseSample(now, tick);
			pan.renderStarted(now + 50_000);
			pan.frameComplete(now + (i == 4 ? 400_000 : 200_000));
		}
		var timing = (java.util.Map<?, ?>) pan.summary(0).get("mouseSampleToCompletion");
		assertEquals(1, timing.get("tickSamples"));
		assertEquals(3, timing.get("normalSamples"));
		assertEquals(0.2, timing.get("tickMedianMs"));
		assertEquals(0.2, timing.get("normalMedianMs"));
		assertEquals(0.2, timing.get("medianMs"));
		assertEquals(0.4, timing.get("p99Ms"));
		assertEquals(0.2, timing.get("p99ChangeMs"));
	}

	@Test
	void noInputAgeIfMissedAndDuplicateReadsCancelOut() {
		CameraPan pan = new CameraPan();
		for (int i = 1; i <= 5; i++) {
			if (i != 3) pan.mouseSample(i * 1000, false);
			if (i == 4) pan.mouseSample(i * 1000 + 1, false);
			pan.renderStarted(i * 1000 + 50);
			pan.frameComplete(i * 1000 + 200);
		}
		assertFalse(pan.summary(0).containsKey("mouseSampleToCompletion"));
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
