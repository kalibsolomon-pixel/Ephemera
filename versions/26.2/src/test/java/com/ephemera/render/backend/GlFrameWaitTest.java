package com.ephemera.render.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.opengl.GL32C.*;

final class GlFrameWaitTest {
	@Test
	void dxgiRetirementOnlyFlushesWhenTheProbeExpires() {
		for (int first : new int[] {GL_ALREADY_SIGNALED, GL_CONDITION_SATISFIED, GL_WAIT_FAILED, GL_TIMEOUT_EXPIRED}) {
			for (int last : new int[] {GL_CONDITION_SATISFIED, GL_WAIT_FAILED, GL_TIMEOUT_EXPIRED}) {
				int[] calls = {0};
				long[] now = {100L};
				var wait = new GlFrameWait((f, flags, timeout) -> {
					assertEquals(77L, f);
					now[0] += 90L;
					if (++calls[0] == 1) {
						assertEquals(0, flags);
						assertEquals(0L, timeout);
						return first;
					}
					assertEquals(GL_SYNC_FLUSH_COMMANDS_BIT, flags);
					assertEquals(Long.MAX_VALUE, timeout);
					return last;
				}, () -> now[0]);
				boolean blocked = first == GL_TIMEOUT_EXPIRED;
				assertEquals(blocked ? last : first, wait.awaitDxgi(77L, 100L));
				assertEquals(blocked ? 2 : 1, calls[0]);
				assertEquals(blocked ? 90L : 0L, wait.probeBeforeBlockNs());
			}
		}
	}

	@Test
	void earlyWaitExitsOnASustainedSlowdownButIgnoresIsolatedHitches() {
		var wait = new GlFrameWait((f, flags, timeout) -> fail(), System::nanoTime);
		long now = 1_000_000_000L;
		for (int i = 0; i < 513; i++) wait.observeSwap(now += 400_000L, 90_000L);
		wait.observeSwap(now += 12_000_000L, 11_000_000L);
		wait.observeSwap(now += 12_000_000L, 11_000_000L);
		for (int i = 0; i < 31; i++) wait.observeSwap(now += 400_000L, 90_000L);
		wait.observeSwap(now += 21_000_000L, 20_000_000L);
		assertTrue(wait.waitBeforeSwap());
		for (int i = 0; i < 32; i++) wait.observeSwap(now += 950_000L, 300_000L);
		assertFalse(wait.waitBeforeSwap());
		wait.observeSwap(now += 12_000_000L, 11_000_000L);
		wait.observeSwap(now += 12_000_000L, 11_000_000L);
		assertFalse(wait.waitBeforeSwap(), "relearn cadence before rearming");
		assertEquals(1, wait.backoffs());
	}

	@Test
	void onlyAutomaticLongDistanceNativeGameplaySwapsCanBackOff() {
		assertTrue(GlFrameWait.monitorSwaps(true, false, 32, null));
		assertFalse(GlFrameWait.monitorSwaps(true, false, 20, null));
		assertFalse(GlFrameWait.monitorSwaps(true, true, 32, null));
		assertFalse(GlFrameWait.monitorSwaps(false, false, 32, null));
		assertFalse(GlFrameWait.monitorSwaps(true, false, 32, "true"));
		assertFalse(GlFrameWait.monitorSwaps(true, false, 32, "false"));
	}

	@Test
	void repeatedSlowSwapsBackOffOnlyDuringFastRendering() {
		var wait = new GlFrameWait((f, flags, timeout) -> fail("must not poll a fence"), System::nanoTime);
		long now = 1_000_000_000L;
		for (int i = 0; i < 600; i++) wait.observeSwap(now += 350_000L, 100_000L);
		wait.observeSwap(now += 10_000_000L, 9_000_000L);
		assertFalse(wait.waitBeforeSwap());
		wait.observeSwap(now += 11_000_000L, 10_000_000L);
		assertTrue(wait.waitBeforeSwap());
		for (int i = 0; i < 600; i++) wait.observeSwap(now += 800_000L, 200_000L);
		assertFalse(wait.waitBeforeSwap());
		for (int i = 0; i < 3; i++) wait.observeSwap(now += 12_000_000L, 10_000_000L);
		assertFalse(wait.waitBeforeSwap());
	}

	@Test
	void swapHitchesCannotHideTheFastCadenceTheyInterrupt() {
		var wait = new GlFrameWait((f, flags, timeout) -> fail(), System::nanoTime);
		long now = 1_000_000_000L;
		for (int i = 0; i < 490; i++) wait.observeSwap(now += 450_000L, 100_000L);
		wait.observeSwap(now += 22_000_000L, 21_000_000L);
		for (int i = 0; i < 6; i++) wait.observeSwap(now += 450_000L, 100_000L);
		wait.observeSwap(now += 21_000_000L, 20_000_000L);
		for (int i = 0; i < 20; i++) wait.observeSwap(now += 450_000L, 100_000L);
		assertTrue(wait.waitBeforeSwap());
		wait.resetSwaps();
		assertFalse(wait.waitBeforeSwap());
	}

	@Test
	void aBreakOrExpiredBackoffRestoresNormalRetirement() {
		var wait = new GlFrameWait((f, flags, timeout) -> fail(), System::nanoTime);
		long now = 1_000_000_000L;
		for (int i = 0; i < 600; i++) wait.observeSwap(now += 400_000L, 90_000L);
		wait.observeSwap(now += 12_000_000L, 11_000_000L);
		wait.observeSwap(now += 12_000_000L, 11_000_000L);
		assertTrue(wait.waitBeforeSwap());
		for (int i = 0; i < 30_000; i++) wait.observeSwap(now += 400_000L, 90_000L);
		assertFalse(wait.waitBeforeSwap());
		wait.observeSwap(now += 12_000_000L, 11_000_000L);
		wait.observeSwap(now += 12_000_000L, 11_000_000L);
		assertTrue(wait.waitBeforeSwap());
		wait.observeSwap(now += 1_000_000_000L, 90_000L);
		assertFalse(wait.waitBeforeSwap());
	}

	@Test
	void onlyUncappedOldestFrameCanPoll() {
		assertTrue(GlFrameWait.eligible(42, 40, Long.MAX_VALUE, true));
		assertFalse(GlFrameWait.eligible(42, 40, Long.MAX_VALUE, false));
		assertFalse(GlFrameWait.eligible(42, 41, Long.MAX_VALUE, true));
		assertTrue(GlFrameWait.eligible(42, 39, Long.MAX_VALUE, true), "three submits in flight");
		assertTrue(GlFrameWait.eligible(42, 38, Long.MAX_VALUE, true), "four submits in flight");
		assertFalse(GlFrameWait.eligible(42, 37, Long.MAX_VALUE, true));
		assertFalse(GlFrameWait.eligible(42, 40, 0, true));
		assertFalse(GlFrameWait.eligible(42, 40, 1000, true));
	}

	@Test
	void fastPathReturnsImmediatelyOnFirstZeroTimeoutPoll() {
		for (int result : new int[]{GL_ALREADY_SIGNALED, GL_CONDITION_SATISFIED, GL_WAIT_FAILED}) {
			int[] calls = {0};
			var wait = new GlFrameWait((fence, flags, timeout) -> {
				assertEquals(3L, fence);
				assertEquals(0L, timeout);
				assertEquals(GL_SYNC_FLUSH_COMMANDS_BIT, flags);
				calls[0]++;
				return result;
			}, () -> fail("no spin clock read expected"));
			assertEquals(result, wait.await(3L));
			assertEquals(1, calls[0]);
		}
	}

	@Test
	void expiredPollFallsStraightThroughToSingleBlockingWaitWithoutSpin() {
		int[] calls = {0};
		var wait = new GlFrameWait((fence, flags, timeout) -> {
			assertEquals(9L, fence);
			int step = calls[0]++;
			if (step == 0) {
				assertEquals(GL_SYNC_FLUSH_COMMANDS_BIT, flags);
				assertEquals(0L, timeout);
				return GL_TIMEOUT_EXPIRED;
			}
			assertEquals(0, flags);
			assertEquals(Long.MAX_VALUE, timeout);
			return GL_CONDITION_SATISFIED;
		}, () -> fail("no spin clock read expected"));
		assertEquals(GL_CONDITION_SATISFIED, wait.await(9L));
		assertEquals(2, calls[0]);
	}
}
