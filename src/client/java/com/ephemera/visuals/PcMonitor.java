package com.ephemera.visuals;

import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.PointerByReference;
import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import org.lwjgl.system.Platform;

/** Looks at the PC once a second while a recording runs: processor speed and load, power and memory. */
final class PcMonitor extends Thread {
	static final String COLUMNS = "  cpuSpd% pcCpu% gameCpu% mainCpu%  heapMB gcMs allocMB/s freeRamMB power";
	private static final List<GarbageCollectorMXBean> COLLECTORS = ManagementFactory.getGarbageCollectorMXBeans();
	private final OperatingSystemMXBean os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
	private final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
	private final long mainThread;
	private volatile String latest = "";
	private volatile boolean stopped;
	private Pointer query, counter;

	PcMonitor(Thread main) {
		super("Ephemera performance recorder");
		mainThread = main.threadId();
		setDaemon(true);
	}

	/** The newest line, to go with {@link #COLUMNS}. */
	String latest() {
		return latest;
	}

	void finish() {
		stopped = true;
		interrupt();
	}

	static long collections() {
		long sum = 0L;
		for (GarbageCollectorMXBean collector : COLLECTORS) sum += collector.getCollectionCount();
		return sum;
	}

	private static long collectionMs() {
		long sum = 0L;
		for (GarbageCollectorMXBean collector : COLLECTORS) sum += collector.getCollectionTime();
		return sum;
	}

	@Override
	public void run() {
		try {
			openSpeed();
		} catch (Throwable unavailable) {
			counter = null;
		}
		long gc = collectionMs(), allocated = threads.getTotalThreadAllocatedBytes(), main = threads.getThreadCpuTime(mainThread), time = System.nanoTime();
		while (!stopped) {
			try {
				Thread.sleep(1000L);
			} catch (InterruptedException stop) {
				break;
			}
			long gcNow = collectionMs(), allocatedNow = threads.getTotalThreadAllocatedBytes(), mainNow = threads.getThreadCpuTime(mainThread), now = System.nanoTime();
			double seconds = (now - time) / 1e9;
			Runtime java = Runtime.getRuntime();
			latest = String.format(Locale.ROOT, "  %7s %6.0f %8.0f %8.0f %7d %4d %9.0f %9d %s", speed(), os.getCpuLoad() * 100, os.getProcessCpuLoad() * 100,
				(mainNow - main) / 1e7 / seconds, java.totalMemory() - java.freeMemory() >> 20, gcNow - gc, (allocatedNow - allocated) / 1e6 / seconds,
				os.getFreeMemorySize() >> 20, power());
			gc = gcNow;
			allocated = allocatedNow;
			main = mainNow;
			time = now;
		}
		if (query != null) function("pdh", "PdhCloseQuery").invokeInt(new Object[] {query});
	}

	/** Physical memory in MB. */
	long memory() {
		return os.getTotalMemorySize() >> 20;
	}

	private static Function function(String library, String name) {
		return NativeLibrary.getInstance(library).getFunction(name);
	}

	/** Speed as a share of the processor's normal one: above 100 with turbo, far below it when too hot or saving power. */
	private void openSpeed() {
		if (Platform.get() != Platform.WINDOWS) return;
		PointerByReference made = new PointerByReference();
		if (function("pdh", "PdhOpenQueryW").invokeInt(new Object[] {null, null, made}) != 0) return;
		query = made.getValue();
		if (function("pdh", "PdhAddEnglishCounterW").invokeInt(new Object[] {query,
			new WString("\\Processor Information(_Total)\\% Processor Performance"), null, made}) != 0) return;
		function("pdh", "PdhCollectQueryData").invokeInt(new Object[] {query});
		counter = made.getValue();
	}

	private String speed() {
		if (counter == null) return "?";
		try (Memory value = new Memory(16)) {
			value.clear();
			if (function("pdh", "PdhCollectQueryData").invokeInt(new Object[] {query}) != 0
				|| function("pdh", "PdhGetFormattedCounterValue").invokeInt(new Object[] {counter, 0x8200, null, value}) != 0) return "?";
			return String.valueOf(Math.round(value.getDouble(8)));
		} catch (RuntimeException | LinkageError unavailable) {
			return "?";
		}
	}

	private static String power() {
		if (Platform.get() != Platform.WINDOWS) return "?";
		try (Memory status = new Memory(12)) {
			if (function("kernel32", "GetSystemPowerStatus").invokeInt(new Object[] {status}) == 0) return "?";
			int plugged = status.getByte(0), percent = status.getByte(2) & 255;
			return (plugged == 1 ? "plugged-in" : plugged == 0 ? "battery" : "?") + (percent > 100 ? "" : "(" + percent + "%)");
		} catch (RuntimeException | LinkageError unavailable) {
			return "?";
		}
	}

	/** The Windows power plan, by its id: people rename them and the names are translated. */
	static String powerPlan() {
		if (Platform.get() != Platform.WINDOWS) return "?";
		try {
			PointerByReference id = new PointerByReference();
			if (function("powrprof", "PowerGetActiveScheme").invokeInt(new Object[] {null, id}) != 0) return "?";
			int first = id.getValue().getInt(0);
			function("kernel32", "LocalFree").invokePointer(new Object[] {id.getValue()});
			return switch (first) {
				case 0x381b4222 -> "Balanced";
				case 0xa1841308 -> "Power saver";
				case 0x8c5e7fda -> "High performance";
				default -> "another one (" + Integer.toHexString(first) + ")";
			};
		} catch (RuntimeException | LinkageError unavailable) {
			return "?";
		}
	}
}
