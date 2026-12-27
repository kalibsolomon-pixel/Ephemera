package com.ephemera.core.pacing;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VulkanFlipPresentTest {
	@Test
	void sustainedBusySpacesProbesWithoutRepeatingFlush() {
		var now = new AtomicLong();
		var calls = new AtomicInteger();
		var flushes = new AtomicInteger();
		var stop = new AtomicBoolean();
		var timing = new VulkanFlipPresent.Timing();
		int result = VulkanFlipPresent.present(0x200, flags -> {
			assertEquals(0x208, flags);
			calls.incrementAndGet();
			now.addAndGet(4_000);
			return now.get() < 10_410_000 ? VulkanFlipPresent.STILL_DRAWING : 0;
		}, flushes::incrementAndGet, stop, now::get, () ->
			now.addAndGet(now.get() < 2_000_000 ? 1_000 : 500_000), timing, 0, true);
		assertEquals(0, result);
		assertEquals(1, flushes.get());
		assertTrue(calls.get() < 180, "Present calls: " + calls.get());
		assertTrue(now.get() < 10_940_000);
		assertEquals(calls.get() - 1, timing.snapshot(1, now.get()).retries());
	}

	@Test
	void spacesOnlySustainedRetriesAndStopsInsideTheWait() {
		var now = new AtomicLong();
		var stop = new AtomicBoolean();
		var timing = new VulkanFlipPresent.Timing();
		int result = VulkanFlipPresent.present(0, flags -> {
			now.addAndGet(9_000);
			return VulkanFlipPresent.STILL_DRAWING;
		}, () -> {}, stop, now::get, () -> {
			if (timing.retries() == 8) {
				// The first eight retries use exactly one pause each, even past 64 us.
				assertEquals(89_000, now.get());
				stop.set(true);
			}
			now.addAndGet(1_000);
		}, timing, 0, true);
		assertEquals(VulkanFlipPresent.STILL_DRAWING, result);
		assertEquals(8, timing.retries());
		assertEquals(90_000, now.get());
	}

	@Test
	void defaultUsesSinglePausePerBusyResponse() {
		var now = new AtomicLong();
		var calls = new AtomicInteger();
		var timing = new VulkanFlipPresent.Timing();
		assertEquals(0, VulkanFlipPresent.present(0, flags -> {
			now.addAndGet(9_000);
			return calls.incrementAndGet() == 17 ? 0 : VulkanFlipPresent.STILL_DRAWING;
		}, () -> {}, new AtomicBoolean(), now::get, () -> now.addAndGet(1_000), timing, 0));
		assertEquals(169_000, now.get());
		assertEquals(16, timing.retries());
	}

	@Test
	void separatesNativePresentFromFlushAndRetryDelay() {
		var timing = new VulkanFlipPresent.Timing();
		var now = new AtomicLong();
		var calls = new AtomicInteger();
		assertEquals(0, VulkanFlipPresent.present(0x200, flags -> {
			now.addAndGet(1_000_000);
			return calls.incrementAndGet() == 1 ? VulkanFlipPresent.STILL_DRAWING : 0;
		}, () -> now.addAndGet(100_000), new AtomicBoolean(), now::get,
			() -> now.addAndGet(500_000), timing, 0));
		assertEquals(new VulkanFlipPresent.SlowPresent(17, 1_000_000, 100_000, 1, 1_000_000, 2_600_000),
			timing.snapshot(17, now.get()));
		assertEquals(0, VulkanFlipPresent.present(0x200, flags -> 0, () -> fail(), new AtomicBoolean(),
			now::get, () -> fail(), timing, now.get()));
		assertNull(timing.snapshot(18, 400_000));
		assertEquals(new VulkanFlipPresent.SlowPresent(19, 9_000_000, 0, 0, 9_000_000, 9_000_000),
			timing.snapshot(19, 9_000_000));
	}

	@Test
	void retriesBusyWithoutRecopyingAndFlushesOnlyOnce() {
		var calls = new AtomicInteger();
		var flushes = new AtomicInteger();
		int hr = VulkanFlipPresent.present(0x200, flags -> {
			assertEquals(0x208, flags);
			return calls.incrementAndGet() < 4 ? VulkanFlipPresent.STILL_DRAWING : 0;
		}, flushes::incrementAndGet, new AtomicBoolean(), () -> 0L, () -> {});
		assertEquals(0, hr);
		assertEquals(4, calls.get());
		assertEquals(1, flushes.get());
	}

	@Test
	void busyBeyondBudgetFailsBeforeRecorded117msStall() {
		var now = new AtomicLong();
		var calls = new AtomicInteger();
		int hr = VulkanFlipPresent.present(0x200, flags -> {
			calls.incrementAndGet();
			return VulkanFlipPresent.STILL_DRAWING;
		}, () -> {}, new AtomicBoolean(), now::get, () -> now.addAndGet(1_000_000));
		assertEquals(VulkanFlipPresent.STILL_DRAWING, hr);
		assertEquals(100, calls.get());
		assertEquals(100_000_000L, now.get());
	}

	@Test
	void firstPresentConsumesTheSameDeadlineAsRetries() {
		var now = new AtomicLong();
		var calls = new AtomicInteger();
		var flushes = new AtomicInteger();
		int hr = VulkanFlipPresent.present(0, flags -> {
			calls.incrementAndGet();
			now.addAndGet(117_000_000L);
			return VulkanFlipPresent.STILL_DRAWING;
		}, flushes::incrementAndGet, new AtomicBoolean(), now::get, () -> fail("deadline already expired"));
		assertEquals(VulkanFlipPresent.STILL_DRAWING, hr);
		assertEquals(1, calls.get());
		assertEquals(1, flushes.get());
	}

	@Test
	void shutdownAndDeviceRemovalNeverRetry() {
		var stop = new AtomicBoolean();
		var calls = new AtomicInteger();
		assertEquals(VulkanFlipPresent.STILL_DRAWING, VulkanFlipPresent.present(0, flags -> {
			calls.incrementAndGet();
			return VulkanFlipPresent.STILL_DRAWING;
		}, () -> stop.set(true), stop, () -> 0, () -> fail("stop requested")));
		assertEquals(1, calls.get());
		assertEquals(0x887A0005, VulkanFlipPresent.present(0, flags -> 0x887A0005,
			() -> fail("device removed"), new AtomicBoolean(), () -> 0, () -> fail("device removed")));
	}
}
