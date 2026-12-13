package benchprobe;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;

/** Keep concurrent cycle duration out of the render interval's collection counters. */
final class GcCounters {
	private final List<GarbageCollectorMXBean> beans;

	GcCounters(boolean concurrent) {
		beans = ManagementFactory.getGarbageCollectorMXBeans().stream()
			.filter(bean -> isConcurrent(bean.getName()) == concurrent).toList();
	}

	static boolean isConcurrent(String name) {
		return name.equals("G1 Concurrent GC") || name.equals("Shenandoah Cycles")
			|| (name.startsWith("ZGC ") && name.endsWith(" Cycles"));
	}

	List<String> names() {
		return beans.stream().map(GarbageCollectorMXBean::getName).toList();
	}

	long count() {
		long sum = 0;
		for (int i = 0; i < beans.size(); i++) sum += Math.max(0L, beans.get(i).getCollectionCount());
		return sum;
	}

	long timeMs() {
		long sum = 0;
		for (var bean : beans) sum += Math.max(0L, bean.getCollectionTime());
		return sum;
	}
}
