package benchprobe;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CameraPanTest {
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
