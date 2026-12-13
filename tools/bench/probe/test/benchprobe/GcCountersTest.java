package benchprobe;

import com.ephemera.core.diagnostics.FrameHitches;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GcCountersTest {
	@Test
	void concurrentCyclesStaySeparateFromPauseAndTraditionalCollectors() {
		for (String name : new String[]{"ZGC Minor Cycles", "ZGC Major Cycles", "ZGC Cycles",
				"G1 Concurrent GC", "Shenandoah Cycles"}) {
			assertTrue(GcCounters.isConcurrent(name), name);
			assertTrue(FrameHitches.isConcurrentCycle(name), name);
		}
		for (String name : new String[]{"ZGC Minor Pauses", "ZGC Major Pauses", "ZGC Pauses",
				"G1 Young Generation", "G1 Old Generation", "Shenandoah Pauses", "Copy", "MarkSweepCompact"}) {
			assertFalse(GcCounters.isConcurrent(name), name);
			assertFalse(FrameHitches.isConcurrentCycle(name), name);
		}
	}
}
