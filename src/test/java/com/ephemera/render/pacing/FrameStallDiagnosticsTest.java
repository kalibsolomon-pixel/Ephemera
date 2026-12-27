package com.ephemera.render.pacing;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FrameStallDiagnosticsTest {
	@Test
	void setupOnlyCountsWhenWorldStageHooksRan() {
		List<String> log = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000, log::add);
		for (int frame = 0; frame < 2; frame++) {
			long start = 1_000_000_000L + frame * 20_000_000L;
			FrameStallDiagnostics.beginFrame(start);
			FrameStallDiagnostics.beginWorld(start);
			if (frame == 0) FrameStallDiagnostics.worldStage("submit", start + 9_000_000L);
			FrameStallDiagnostics.endWorld(start + 10_000_000L);
			FrameStallDiagnostics.addRenderNs(10_000_000L);
			assertTrue(FrameStallDiagnostics.finishFrame(start + 11_000_000L, true));
		}
		assertTrue(log.getFirst().contains("stage=setup/9.00ms"));
		assertFalse(log.getLast().contains("stage="));
	}

	@Test
	void worldStagesAreInclusiveAndNeverLeakAcrossFrames() {
		List<String> log = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000, log::add);
		long start = 1_000_000_000L;
		FrameStallDiagnostics.beginFrame(start);
		FrameStallDiagnostics.beginWorld(start);
		FrameStallDiagnostics.worldStage("prepare", start + 250_000L);
		FrameStallDiagnostics.worldStage("graph", start + 11_250_000L);
		FrameStallDiagnostics.endWorld(start + 12_000_000L);
		FrameStallDiagnostics.addRenderNs(12_000_000L);
		assertTrue(FrameStallDiagnostics.finishFrame(start + 13_000_000L, true));
		assertTrue(log.getFirst().contains("stage=prepare/11.00ms"));
		assertTrue(log.getFirst().contains("world=12.00ms"));
		assertTrue(log.getFirst().contains("other=13.00ms"));
		FrameStallDiagnostics.beginFrame(start + 15_000_000L);
		FrameStallDiagnostics.beginWorld(start + 15_000_000L);
		FrameStallDiagnostics.worldStage("hand", start + 16_000_000L);
		FrameStallDiagnostics.endWorld(start + 25_000_000L);
		FrameStallDiagnostics.addRenderNs(10_000_000L);
		assertTrue(FrameStallDiagnostics.finishFrame(start + 26_000_000L, true));
		assertTrue(log.getLast().contains("stage=hand/9.00ms"));
		assertFalse(log.getLast().contains("prepare"));
	}

	@Test
	void renderAndQueueDetailsDoNotDoubleCountTimeOrLeakIntoTheNextFrame() {
		List<String> log = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000, log::add);
		long start = 1_000_000_000L;
		FrameStallDiagnostics.beginFrame(start);
		FrameStallDiagnostics.addRenderNs(12_000_000L);
		FrameStallDiagnostics.recordWorldRender(10_000_000L);
		FrameStallDiagnostics.recordGraphPass("main", 9_000_000L);
		FrameStallDiagnostics.recordGraphPass("clouds", 3_000_000L);
		FrameStallDiagnostics.recordDxgiWorkerStall("PRESENT", 4_000_000L, 12L);
		FrameStallDiagnostics.recordGlQueue(6, 5, 6, 2, 2);
		assertTrue(FrameStallDiagnostics.finishFrame(start + 16_000_000L, true));
		assertTrue(log.getFirst().contains("world=10.00ms"));
		assertTrue(log.getFirst().contains("pass=main/9.00ms"));
		assertTrue(log.getFirst().contains("queue=6/5"));
		assertTrue(log.getFirst().contains("other=16.00ms"));
		FrameStallDiagnostics.beginFrame(start + 25_000_000L);
		FrameStallDiagnostics.addRenderNs(9_000_000L);
		assertTrue(FrameStallDiagnostics.finishFrame(start + 34_000_000L, true));
		assertFalse(log.getLast().contains("pass=main"));
		assertFalse(log.getLast().contains("queue="));
	}

	@Test
	void childTimingsFollowTheSlowestOuterPacketWithoutChargingTwice() {
		List<String> log = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000, log::add);
		long start = 1_000_000_000L;
		FrameStallDiagnostics.beginFrame(start);
		FrameStallDiagnostics.beginBundle();
		assertTrue(FrameStallDiagnostics.timingBundle());
		assertFalse(FrameStallDiagnostics.repeatedTeamWarning());
		assertTrue(FrameStallDiagnostics.repeatedTeamWarning());
		FrameStallDiagnostics.recordSpawn(String.class, true, 2_500_000);
		FrameStallDiagnostics.recordSpawn(String.class, false, 500_000);
		FrameStallDiagnostics.recordBundleChild(Integer.class, 3_000_000, true);
		FrameStallDiagnostics.recordBobbyWork(true, 1_000_000);
		FrameStallDiagnostics.recordBobbyWork(false, 2_000_000);
		FrameStallDiagnostics.recordBundleChild(String.class, 4_000_000, false);
		FrameStallDiagnostics.recordSlowPacket(8_000_000, new Object());
		FrameStallDiagnostics.endBundle();
		FrameStallDiagnostics.beginBundle();
		assertFalse(FrameStallDiagnostics.repeatedTeamWarning());
		FrameStallDiagnostics.recordBundleChild(Long.class, 5_000_000, false);
		FrameStallDiagnostics.recordBobbyWork(true, 4_000_000);
		FrameStallDiagnostics.recordSlowPacket(5_000_000, new Object());
		FrameStallDiagnostics.endBundle();
		assertFalse(FrameStallDiagnostics.timingBundle());
		assertFalse(FrameStallDiagnostics.repeatedTeamWarning());
		FrameStallDiagnostics.addPacketNs(13_000_000);
		assertTrue(FrameStallDiagnostics.finishFrame(start + 14_000_000, true));
		assertTrue(log.getFirst().contains("bundle(children=2/7.00ms chunks=1/3.00ms max=String/4.00ms)"));
		assertTrue(log.getFirst().contains("bobby(save=1/1.00ms load=1/2.00ms)"));
		assertTrue(log.getFirst().contains("spawn(create=2.50ms add=0.50ms peak=String/2.50ms)"));
		assertTrue(log.getFirst().contains("other=1.00ms"));

		FrameStallDiagnostics.beginFrame(start + 20_000_000);
		FrameStallDiagnostics.beginBundle();
		FrameStallDiagnostics.recordBundleChild(Long.class, 3_000_000, false);
		FrameStallDiagnostics.recordSlowPacket(3_000_000, new Object());
		FrameStallDiagnostics.endBundle();
		FrameStallDiagnostics.recordSlowPacket(9_000_000, "later packet");
		assertTrue(FrameStallDiagnostics.finishFrame(start + 34_000_000, true));
		assertFalse(log.getLast().contains("bundle("));
		assertFalse(log.getLast().contains("bobby("));
		assertFalse(log.getLast().contains("spawn("));
	}

	@AfterEach
	void cleanup() {
		FrameStallDiagnostics.setBackendSnapshotter(null);
		FrameStallDiagnostics.restoreDefaultsForTest();
	}

	@Test
	void attributesEachPhaseAndBackendTimelineOnOutlierFrame() {
		List<String> logged = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000L, logged::add);
		FrameStallDiagnostics.setBackendSnapshotter(out -> {
			out[0] = 400L; // vkSub
			out[1] = 398L; // vkDone
			out[2] = 400L; // dxRen
			out[3] = 399L; // dxEnq
			out[4] = 398L; // dxPres
			out[5] = 396L; // dxFence
		});

		long t0 = 1_000_000_000L;
		FrameStallDiagnostics.beginFrame(t0);
		FrameStallDiagnostics.recordPreInputWait(1_500_000L,
			FrameStallDiagnostics.PREIN_QUEUE_LIMIT | FrameStallDiagnostics.PREIN_VK_TIMELINE);
		FrameStallDiagnostics.addReflexWaitNs(250_000L);
		FrameStallDiagnostics.markBeforePollEvents(t0 + 1_750_000L);
		FrameStallDiagnostics.markAfterPollEvents(t0 + 2_250_000L); // 0.50ms poll
		FrameStallDiagnostics.addPacketNs(400_000L);
		FrameStallDiagnostics.addTickNs(600_000L);
		FrameStallDiagnostics.addAcquireNs(300_000L);
		FrameStallDiagnostics.addPipelineCompileNs(1_200_000L);
		FrameStallDiagnostics.addBufferCreateNs(700_000L);
		FrameStallDiagnostics.addFenceWaitNs(15_000_000L);
		FrameStallDiagnostics.addSubmitNs(900_000L);
		FrameStallDiagnostics.addCommitNs(100_000L);

		// 22.00ms total -> 0.55ms unattributed "other"
		boolean emitted = FrameStallDiagnostics.finishFrame(t0 + 22_000_000L, true);
		assertTrue(emitted);
		assertEquals(1, logged.size());
		String line = logged.get(0);
		assertTrue(line.contains("Frame stall 22.00ms"), line);
		assertTrue(line.contains("preIn=1.50ms(3)"), line);
		assertTrue(line.contains("reflex=0.25ms"), line);
		assertTrue(line.contains("poll=0.50ms"), line);
		assertTrue(line.contains("pkt=0.40ms"), line);
		assertTrue(line.contains("tick=0.60ms"), line);
		assertTrue(line.contains("acq=0.30ms"), line);
		assertTrue(line.contains("pipe=1.20ms(1)"), line);
		assertTrue(line.contains("buf=0.70ms(1)"), line);
		assertTrue(line.contains("fence=15.00ms(1)"), line);
		assertTrue(line.contains("submit=0.90ms(1)"), line);
		assertTrue(line.contains("commit=0.10ms"), line);
		assertTrue(line.contains("other=0.55ms"), line);
		assertTrue(line.contains("vkSub=400 vkDone=398(behind=2)"), line);
		assertTrue(line.contains("dx=400/399/398/396"), line);
	}

	@Test
	void ignoresNormalAndBackgroundFramesAndRateLimitsBursts() {
		List<String> logged = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000L, logged::add);

		long t = 2_000_000_000L;
		// Below threshold -> silent
		FrameStallDiagnostics.beginFrame(t);
		assertFalse(FrameStallDiagnostics.finishFrame(t + 7_900_000L, true));
		// Background/paused -> silent
		FrameStallDiagnostics.beginFrame(t + 10_000_000L);
		assertFalse(FrameStallDiagnostics.finishFrame(t + 30_000_000L, false));
		assertTrue(logged.isEmpty());

		// Burst of 10 consecutive stalls within 100ms: logs first 8, suppresses 2, reports suppressed after refill
		long cur = t + 50_000_000L;
		for (int i = 0; i < 10; i++) {
			FrameStallDiagnostics.beginFrame(cur);
			FrameStallDiagnostics.finishFrame(cur + 10_000_000L + i * 1_000_000L, true);
			cur += 11_000_000L;
		}
		assertEquals(8, logged.size());

		// After 300ms token refill, next outlier logs and includes suppressed count + max
		cur += 300_000_000L;
		FrameStallDiagnostics.beginFrame(cur);
		assertTrue(FrameStallDiagnostics.finishFrame(cur + 9_000_000L, true));
		assertEquals(9, logged.size());
		assertTrue(logged.get(8).contains("[+2 suppressed, max=19.00ms]"), logged.get(8));
	}

	@Test
	void suppressesNormalCappedFramesWhileStillLoggingGenuineOverruns() {
		List<String> logged = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000L, logged::add);

		long period120FpsNs = 1_000_000_000L / 120; // 8.33ms
		long t = 5_000_000_000L;
		// Normal 8.33ms frame under a 120 FPS cap -> silent (threshold scales to ~14.5ms)
		FrameStallDiagnostics.beginFrame(t);
		assertFalse(FrameStallDiagnostics.finishFrame(t + 8_400_000L, true, period120FpsNs));
		assertTrue(logged.isEmpty());

		// Real 16.0ms hitch under a 120 FPS cap -> still logged
		FrameStallDiagnostics.beginFrame(t + 20_000_000L);
		assertTrue(FrameStallDiagnostics.finishFrame(t + 36_000_000L, true, period120FpsNs));
		assertEquals(1, logged.size());
		assertTrue(logged.get(0).contains("Frame stall 16.00ms"), logged.get(0));
	}

	@Test
	void tracksPollCyclesSubtractsNestedTickWorkAndScalesForLowFpsUncapped() {
		List<String> logged = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000L, logged::add);

		// 1. Poll cycles + disjoint nested tick work (2ms buf + 3ms pipe inside 7ms tick -> net tick=2ms, other=1ms)
		long t0 = 9_000_000_000L;
		FrameStallDiagnostics.beginFrame(t0);
		FrameStallDiagnostics.markBeforePollEvents(t0);
		FrameStallDiagnostics.addPollCycles(1_500_000L);
		FrameStallDiagnostics.markAfterPollEvents(t0 + 12_000_000L);
		FrameStallDiagnostics.beginTick();
		FrameStallDiagnostics.addBufferCreateNs(2_000_000L);
		FrameStallDiagnostics.addPipelineCompileNs(3_000_000L);
		FrameStallDiagnostics.endTick(7_000_000L);
		assertTrue(FrameStallDiagnostics.finishFrame(t0 + 20_000_000L, true, 0L, 400_000L));
		assertEquals(1, logged.size());
		String line = logged.get(0);
		assertTrue(line.contains("poll=12.00ms(1.5Mcyc)"), line);
		assertTrue(line.contains("tick=2.00ms"), line);
		assertTrue(line.contains("pipe=3.00ms(1)"), line);
		assertTrue(line.contains("buf=2.00ms(1)"), line);
		assertTrue(line.contains("other=1.00ms"), line);

		// 2. Mid-FPS uncapped rig (250 FPS, 4.0ms EWMA): threshold = 10.0ms so a 12ms PvP hitch is still logged.
		long t1 = t0 + 50_000_000L;
		FrameStallDiagnostics.beginFrame(t1);
		assertFalse(FrameStallDiagnostics.finishFrame(t1 + 9_000_000L, true, 0L, 4_000_000L));
		FrameStallDiagnostics.beginFrame(t1 + 15_000_000L);
		assertTrue(FrameStallDiagnostics.finishFrame(t1 + 27_000_000L, true, 0L, 4_000_000L));
		assertEquals(2, logged.size());

		// 3. Low-FPS uncapped rig (~60 FPS, 16.7ms EWMA): normal 17ms frame suppressed (threshold = 35.4ms), 40ms hitch logged.
		long t2 = t1 + 60_000_000L;
		FrameStallDiagnostics.beginFrame(t2);
		assertFalse(FrameStallDiagnostics.finishFrame(t2 + 17_000_000L, true, 0L, 16_700_000L));
		FrameStallDiagnostics.beginFrame(t2 + 25_000_000L);
		assertTrue(FrameStallDiagnostics.finishFrame(t2 + 65_000_000L, true, 0L, 16_700_000L));
		assertEquals(3, logged.size());

		// 4. Outer poll-cycle sampling (SDL3 / no-mixin fallback) records poll cycles on polls >= 0.5ms.
		long t3 = t2 + 100_000_000L;
		assertTrue(FrameStallDiagnostics.wantsOuterPollCycles());
		FrameStallDiagnostics.beginFrame(t3);
		FrameStallDiagnostics.markBeforePollEvents(t3, 10_000_000L);
		assertTrue(FrameStallDiagnostics.markAfterPollEvents(t3 + 9_500_000L));
		FrameStallDiagnostics.finishOuterPollCycles(10_400_000L);
		assertTrue(FrameStallDiagnostics.finishFrame(t3 + 10_000_000L, true, 0L, 400_000L));
		assertEquals(4, logged.size());
		assertTrue(logged.get(3).contains("poll=9.50ms(0.4Mcyc)"), logged.get(3));

		// Once GLFW poll mixin claims ownership, outer poll-cycle sampling stands down.
		FrameStallDiagnostics.markPollCyclesOwnedByMixin();
		assertFalse(FrameStallDiagnostics.wantsOuterPollCycles());
	}

	@Test
	void mixinOwnedPollRecordingAvoidsOuterDoubleCountAndEmitsInputDiagSummary() {
		List<String> logged = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000L, logged::add);
		FrameStallDiagnostics.configureInputDiagForTest(true, logged::add);
		FrameStallDiagnostics.markPollCyclesOwnedByMixin();

		var metrics = new com.ephemera.core.platform.BoundedPumpPolicy.PollMetrics();
		metrics.messagesDispatched = 3;
		metrics.staleMovesRemoved = 1;
		metrics.maxPeekNs = 25_000L;
		metrics.maxDispatchNs = 18_000L;

		long t0 = 1_000_000_000L;
		FrameStallDiagnostics.beginFrame(t0);
		FrameStallDiagnostics.beginInputDiagFrame(true, "buffered+bounded", 8000);
		FrameStallDiagnostics.markBeforePollEvents(t0, 0L);
		// Mixin records 4.0ms poll wall time + 2.0M cycles; outer gap of 9.0ms must NOT double-count.
		FrameStallDiagnostics.recordExecutedPoll(4_000_000L, 2_000_000L, true, false, metrics);
		assertFalse(FrameStallDiagnostics.markAfterPollEvents(t0 + 9_000_000L));
		FrameStallDiagnostics.recordGameplayMouseSample(true, t0 + 9_500_000L);
		FrameStallDiagnostics.recordGameplayFrameForInputDiag(t0 + 10_000_000L, true, "buffered+bounded", 8000);
		assertTrue(FrameStallDiagnostics.finishFrame(t0 + 10_000_000L, true, 0L, 400_000L));
		assertEquals(1, logged.size());
		assertTrue(logged.get(0).contains("poll=4.00ms(2.0Mcyc)"), logged.get(0));

		// Simulate a single zero-motion frame gap within 2 ms of continuous motion, plus skipped poll,
		// then switch mode at frame head BEFORE the new mode's poll runs -> prior mode flushes cleanly
		// without being contaminated by the new mode's vanilla poll!
		FrameStallDiagnostics.recordSkippedPoll();
		FrameStallDiagnostics.recordGameplayMouseSample(false, t0 + 10_000_000L);
		FrameStallDiagnostics.recordGameplayMouseSample(true, t0 + 10_500_000L);
		long tModeSwitch = t0 + 20_000_000L;
		FrameStallDiagnostics.beginFrame(tModeSwitch);
		FrameStallDiagnostics.beginInputDiagFrame(true, "unbuffered+vanilla(raw)", 8000);
		FrameStallDiagnostics.recordExecutedPoll(100_000L, 50_000L, false, true, null);

		assertEquals(2, logged.size());
		String diag = logged.get(1);
		assertTrue(diag.contains("InputDiag ["), diag);
		assertTrue(diag.contains("active mode=buffered+bounded hz=8000"), diag);
		assertTrue(diag.contains("bounded=1 vanilla=0 skip=1"), diag);
		assertTrue(diag.contains("msgs=3 movesRm=1"), diag);
		assertTrue(diag.contains(">=3ms=1"), diag);
		assertTrue(diag.contains("motion=2 zeroGaps=1"), diag);
	}

	@Test
	void attributesTasksMultiPollsAndPeakDxgiWorkerStallPhase() {
		List<String> logged = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(8_000_000L, logged::add);
		FrameStallDiagnostics.markPollCyclesOwnedByMixin();

		long t0 = 5_000_000_000L;
		FrameStallDiagnostics.beginFrame(t0);
		FrameStallDiagnostics.recordExecutedPoll(2_000_000L, 1_000_000L, false, true, null);
		FrameStallDiagnostics.recordExecutedPoll(1_500_000L, 500_000L, false, true, null);
		FrameStallDiagnostics.addPacketNs(500_000L);
		FrameStallDiagnostics.addTaskNs(4_000_000L);
		// Longer worker phase must overwrite shorter earlier sample.
		FrameStallDiagnostics.recordDxgiWorkerStall("VK_WAIT", 3_000_000L, 100L);
		FrameStallDiagnostics.recordDxgiWorkerStall("PRESENT", 11_500_000L, 101L, 47L);
		FrameStallDiagnostics.recordDxgiWorkerStall("COPY", 2_000_000L, 102L);
		FrameStallDiagnostics.recordPreInputWait(12_000_000L, FrameStallDiagnostics.PREIN_QUEUE_LIMIT);

		assertTrue(FrameStallDiagnostics.finishFrame(t0 + 21_000_000L, true));
		assertEquals(1, logged.size());
		String line = logged.get(0);
		assertTrue(line.contains("poll=3.50ms(1.5Mcyc,2x)"), line);
		assertTrue(line.contains("task=4.00ms"), line);
		assertTrue(line.contains("other=1.00ms"), line);
		assertTrue(line.contains("wStall=PRESENT(11.50ms,#101)"), line);
		assertTrue(line.contains("vkPairsTotal=47"), line);
	}

	@Test
	void win32ThreadPriorityBoostNeverDowngradesHigherPriorityThreads() {
		assertTrue(com.ephemera.platform.Win32DisplayRuntime.shouldRaiseThreadPriority(-1, 1));
		assertTrue(com.ephemera.platform.Win32DisplayRuntime.shouldRaiseThreadPriority(0, 1));
		assertFalse(com.ephemera.platform.Win32DisplayRuntime.shouldRaiseThreadPriority(1, 1));
		assertFalse(com.ephemera.platform.Win32DisplayRuntime.shouldRaiseThreadPriority(2, 1));
		assertFalse(com.ephemera.platform.Win32DisplayRuntime.shouldRaiseThreadPriority(0x7FFFFFFF, 1));
	}

	@Test
	void attributesSoundInclusiveRenderPhasesSlowestBufferLabelAndTickSplit() {
		List<String> logged = new ArrayList<>();
		FrameStallDiagnostics.configureForTest(3_000_000L, logged::add);
		FrameStallDiagnostics.configureInputDiagForTest(true, logged::add);

		long t0 = 15_000_000_000L;
		FrameStallDiagnostics.beginFrame(t0);
		FrameStallDiagnostics.beginInputDiagFrame(true, "buffered+bounded", 2000);
		// Sound nested inside tick subtracts from tickNs without double counting.
		FrameStallDiagnostics.beginTick();
		FrameStallDiagnostics.addSoundNs(1_500_000L);
		FrameStallDiagnostics.endTick(2_500_000L); // net tick = 1.00ms, snd = 1.50ms
		// Two buffer creations: slowest label wins.
		FrameStallDiagnostics.addBufferCreateNs(2_000_000L, "TerrainVertex");
		FrameStallDiagnostics.addBufferCreateNs(300_000L, "SmallStaging");
		// Inclusive sub-phases appear in brackets without subtracting from otherNs.
		FrameStallDiagnostics.addExtractNs(1_200_000L);
		FrameStallDiagnostics.addBlockEntityExtractNs(200_000L);
		FrameStallDiagnostics.addRegionSnapshotNs(100_000L);
		FrameStallDiagnostics.addRegionSnapshotNs(300_000L);
		FrameStallDiagnostics.addChunkUnloadNs(800_000L);
		FrameStallDiagnostics.addUploadNs(800_000L);
		FrameStallDiagnostics.addRenderNs(2_400_000L);
		FrameStallDiagnostics.addGuiNs(400_000L);
		// Total = 6.00ms -> disjoint measured = 1.00 + 1.50 + 2.30 = 4.80ms -> other = 1.20ms.
		FrameStallDiagnostics.recordGameplayFrameForInputDiag(t0 + 6_000_000L, true, "buffered+bounded", 2000);
		assertTrue(FrameStallDiagnostics.finishFrame(t0 + 6_000_000L, true));
		assertEquals(1, logged.size());
		String stall = logged.get(0);
		assertTrue(stall.contains("blockEntities=0.20ms snapshots=0.40ms(2) unload=0.80ms(1)"), stall);
		assertTrue(stall.contains("tick=1.00ms"), stall);
		assertTrue(stall.contains("snd=1.50ms"), stall);
		assertTrue(stall.contains("buf=2.30ms(2:TerrainVertex)"), stall);
		assertTrue(stall.contains("other=1.20ms"), stall);
		assertTrue(stall.contains("[ext=1.20ms upl=0.80ms ren=2.40ms gui=0.40ms]"), stall);

		// Add a fast non-tick frame, then flush InputDiag via mode switch.
		long t1 = t0 + 10_000_000L;
		FrameStallDiagnostics.beginFrame(t1);
		FrameStallDiagnostics.recordSlowPacket(1_500_000L, "IgnoredSub2ms");
		FrameStallDiagnostics.recordGameplayFrameForInputDiag(t1 + 400_000L, true, "buffered+bounded", 2000);
		assertFalse(FrameStallDiagnostics.finishFrame(t1 + 400_000L, true));
		FrameStallDiagnostics.beginFrame(t1 + 1_000_000L);
		FrameStallDiagnostics.beginInputDiagFrame(true, "unbuffered+vanilla(raw)", 2000);
		assertEquals(2, logged.size());
		String diag = logged.get(1);
		assertTrue(diag.contains("frames=2 (>2ms=1 >4.17ms=1 >8ms=0 max=6.00ms)"), diag);
		assertTrue(diag.contains("tickFrames=1(>2ms=1 >4.17ms=1 >8ms=0)"), diag);

		// Slowest packet >= 2ms, nested packet class naming, pipeline name, bounded-pump handoff,
		// production needsFrameCheck/finishSubThresholdFrame routing, and adaptive threshold bounds.
		long t2 = t1 + 5_000_000L;
		FrameStallDiagnostics.configureForTest(8_000_000L, logged::add);
		FrameStallDiagnostics.markPollCyclesOwnedByMixin();
		// Fast < 2ms frame: needsFrameCheck returns false so production fast-exits without checking Minecraft state.
		FrameStallDiagnostics.beginFrame(t2);
		assertFalse(FrameStallDiagnostics.needsFrameCheck(t2 + 1_500_000L));
		FrameStallDiagnostics.clearFrame();
		// 3.0ms foreground frame via production sub-threshold route -> sub 2-4ms.
		FrameStallDiagnostics.beginFrame(t2 + 2_000_000L);
		assertTrue(FrameStallDiagnostics.needsFrameCheck(t2 + 5_000_000L));
		assertFalse(FrameStallDiagnostics.isOutlierFrame(t2 + 5_000_000L));
		FrameStallDiagnostics.finishSubThresholdFrame(t2 + 5_000_000L, true);
		// 5.5ms foreground frame via production sub-threshold route -> sub 4-8ms.
		FrameStallDiagnostics.beginFrame(t2 + 6_000_000L);
		assertTrue(FrameStallDiagnostics.needsFrameCheck(t2 + 11_500_000L));
		assertFalse(FrameStallDiagnostics.isOutlierFrame(t2 + 11_500_000L));
		FrameStallDiagnostics.finishSubThresholdFrame(t2 + 11_500_000L, true);
		// 5.5ms non-foreground (menu/loading) frame must NOT be counted.
		FrameStallDiagnostics.beginFrame(t2 + 12_000_000L);
		FrameStallDiagnostics.finishSubThresholdFrame(t2 + 17_500_000L, false);
		// Ordinary 16.7ms 60 FPS capped frame (below 27ms cap floor) and 10ms frame under 20ms adaptive
		// floor must NOT be misclassified into the 4-8ms bucket.
		FrameStallDiagnostics.beginFrame(t2 + 20_000_000L);
		assertFalse(FrameStallDiagnostics.finishFrame(t2 + 36_700_000L, true, 16_666_667L, 0L));
		FrameStallDiagnostics.beginFrame(t2 + 40_000_000L);
		assertFalse(FrameStallDiagnostics.finishFrame(t2 + 50_000_000L, true, 0L, 9_000_000L));
		long t3 = t2 + 60_000_000L;
		FrameStallDiagnostics.beginFrame(t3);
		FrameStallDiagnostics.addPacketNs(7_500_000L);
		FrameStallDiagnostics.recordSlowPacket(6_200_000L, new NestedPacketStub.Pos());
		FrameStallDiagnostics.recordSlowPacket(2_100_000L, "ShorterIgnored");
		FrameStallDiagnostics.addPipelineCompileNs(4_000_000L, "minecraft:pipeline/gui_textured");
		FrameStallDiagnostics.addPipelineCompileNs(1_000_000L, "minecraft:pipeline/shorter");
		var hm = new com.ephemera.core.platform.BoundedPumpPolicy.PollMetrics();
		hm.handoffVanilla = true;
		hm.handoffReason = com.ephemera.core.platform.BoundedPumpPolicy.HANDOFF_LOST_ELIGIBILITY;
		hm.maxPeekNs = 420_000L;
		hm.maxDispatchNs = 180_000L;
		hm.budgetExhausted = true;
		FrameStallDiagnostics.recordExecutedPoll(1_500_000L, 500_000L, false, true, 300_000L, 1_200_000L, hm);
		// A subsequent ineligible poll in the same frame must not overwrite the more specific handoff reason.
		var inel = new com.ephemera.core.platform.BoundedPumpPolicy.PollMetrics();
		inel.handoffVanilla = true;
		inel.handoffReason = com.ephemera.core.platform.BoundedPumpPolicy.HANDOFF_INELIGIBLE;
		FrameStallDiagnostics.recordExecutedPoll(100_000L, 20_000L, false, true, 10_000L, 90_000L, inel);
		assertTrue(FrameStallDiagnostics.finishFrame(t3 + 14_000_000L, true));
		assertEquals(3, logged.size());
		String line3 = logged.get(2);
		assertFalse(line3.contains("blockEntities=") || line3.contains(" snapshots=") || line3.contains(" unload="), line3);
		assertTrue(line3.contains("pkt=7.50ms(FrameStallDiagnosticsTest$NestedPacketStub$Pos:6.20ms)"), line3);
		assertTrue(line3.contains("pipe=5.00ms(2:minecraft:pipeline/gui_textured)"), line3);
		assertTrue(line3.contains("pollDet(b=0(2att)/0.31ms v=2/1.29ms pk=0.42ms dp=0.18ms ex=1)"), line3);
		assertTrue(line3.contains("handoff=lost_elig"), line3);
		assertTrue(line3.contains("sub(2-4ms=1,4-8ms=1)"), line3);

		// Pure HANDOFF_INELIGIBLE frame still emits handoff=ineligible and attributes the bounded attempt.
		long t4 = t3 + 30_000_000L;
		FrameStallDiagnostics.beginFrame(t4);
		FrameStallDiagnostics.recordExecutedPoll(12_000_000L, 2_000_000L, true, false, true, 20_000L, 11_980_000L, inel);
		assertTrue(FrameStallDiagnostics.finishFrame(t4 + 13_000_000L, true));
		assertEquals(4, logged.size());
		String line4 = logged.get(3);
		assertTrue(line4.contains("pollDet(b=0(1att)/0.02ms v=1/11.98ms pk=0.00ms dp=0.00ms ex=0)"), line4);
		assertTrue(line4.contains("handoff=ineligible"), line4);

		// When bounded poll was NOT attempted (e.g. disabled), bounded count and bounded time must both stay zero.
		long t5 = t4 + 30_000_000L;
		FrameStallDiagnostics.beginFrame(t5);
		FrameStallDiagnostics.recordExecutedPoll(10_000_000L, 1_000_000L, false, false, true, 50_000L, 10_000_000L, null);
		assertTrue(FrameStallDiagnostics.finishFrame(t5 + 11_000_000L, true));
		assertEquals(5, logged.size());
		String line5 = logged.get(4);
		assertTrue(line5.contains("pollDet(b=0/0.00ms v=1/10.00ms pk=0.00ms dp=0.00ms ex=0)"), line5);
	}

	private static final class NestedPacketStub {
		private static final class Pos {}
	}
}
