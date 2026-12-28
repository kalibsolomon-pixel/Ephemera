package com.ephemera.mixin.common;

import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WaveNPalettedContainerLockTest {

	private static final class DummyContainer extends PalettedContainerFastMixin<Object> {
	}

	@Test
	void uncontendedAcquireReleaseCycleSucceeds() {
		DummyContainer container = new DummyContainer();
		for (int i = 0; i < 16; i++) {
			container.acquire();
			container.release();
		}
	}

	@Test
	void sameThreadDoubleAcquireThrowsReportedExceptionInsteadOfDeadlocking() {
		DummyContainer container = new DummyContainer();
		container.acquire();
		try {
			ReportedException ex = assertThrows(ReportedException.class, container::acquire);
			assertTrue(ex.getReport().getTitle().contains("PalettedContainer"));
		} finally {
			container.release();
		}
		// Cleanly usable after release.
		container.acquire();
		container.release();
	}

	@Test
	void crossThreadContentionThrowsOnBothThreads() throws InterruptedException {
		// The first ReportedException probes system hardware. Keep that one-time
		// Windows initialization outside the five-second deadlock check.
		CrashReport.preload();
		DummyContainer container = new DummyContainer();
		container.acquire();

		AtomicReference<Throwable> otherFailure = new AtomicReference<>();
		Thread contender = new Thread(() -> {
			try {
				container.acquire();
			} catch (Throwable t) {
				otherFailure.set(t);
			}
		}, "test-paletted-contender");
		contender.start();
		contender.join(5000);

		assertNotNull(otherFailure.get(), "Contending thread must fail acquire");
		assertInstanceOf(ReportedException.class, otherFailure.get());

		// Holder release must also report the concurrent contender and unlock cleanly.
		assertThrows(ReportedException.class, container::release);

		container.acquire();
		container.release();
	}
}
