package com.ephemera.core.diagnostics;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.OperatingSystemMXBean;
import com.sun.management.VMOption;

import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Suggests Java arguments that replace G1's stop-the-world pauses (about 17 ms every 20 seconds in
 * a 4 GB game) with ZGC, whose pauses stay below 0.1 ms. The collector cannot change after startup,
 * so the player has to add these in the launcher.
 *
 * <p>Java refuses to start when two collectors are requested. Nothing is suggested unless Java
 * picked G1 by itself, nor on small heaps and weak PCs, where ZGC has not been shown to help.
 */
public final class JavaSettingsAdvice {
	static final int MIN_PROCESSORS = 8;
	static final long MIN_HEAP = 4000L << 20;
	static final long MIN_MEMORY = 7L << 30; // An 8 GB PC reports a little less.

	/** A JVM flag's value, and whether someone set it rather than Java choosing it. */
	record Flag(String value, boolean chosen) {
		boolean on() {
			return "true".equals(value);
		}
	}

	private JavaSettingsAdvice() {}

	/** Arguments to add for the running JVM, or null when there is nothing safe to suggest. */
	public static String forThisJvm() {
		try {
			HotSpotDiagnosticMXBean vm = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
			OperatingSystemMXBean os = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
			if (vm == null || os == null) {
				return null;
			}
			Runtime runtime = Runtime.getRuntime();
			return suggest(name -> read(vm, name), ManagementFactory.getRuntimeMXBean().getInputArguments(),
				System.getProperty("java.vm.name", "") + ' ' + System.getProperty("java.vendor.version", ""),
				runtime.availableProcessors(), runtime.maxMemory(), os.getTotalMemorySize());
		} catch (RuntimeException | LinkageError e) {
			return null; // Another JVM, or a runtime without the management modules.
		}
	}

	private static Flag read(HotSpotDiagnosticMXBean vm, String name) {
		try {
			VMOption option = vm.getVMOption(name);
			return new Flag(option.getValue(), option.getOrigin() != VMOption.Origin.DEFAULT
				&& option.getOrigin() != VMOption.Origin.ERGONOMIC);
		} catch (IllegalArgumentException e) {
			return null; // This JVM does not have the flag, or keeps it locked.
		}
	}

	static String suggest(Function<String, Flag> flags, List<String> arguments, String vmName,
			int processors, long heap, long memory) {
		Flag g1 = flags.apply("UseG1GC");
		Flag zgc = flags.apply("UseZGC");
		Flag pauseTarget = flags.apply("MaxGCPauseMillis");
		if (g1 == null || !g1.on() || g1.chosen() || zgc == null || zgc.chosen()
				|| pauseTarget != null && pauseTarget.chosen()) {
			return null;
		}
		for (String argument : arguments) {
			if (argument.matches("-XX:[+-]?G1.*")) {
				return null; // Tuned for G1 on purpose.
			}
		}
		// Graal's compiler rejects ZGC in some releases, which would stop the game from starting.
		if (vmName.toLowerCase(Locale.ROOT).contains("graal")) {
			return null;
		}
		if (processors < MIN_PROCESSORS || heap < MIN_HEAP || memory < MIN_MEMORY || memory < heap + heap / 2) {
			return null;
		}
		StringBuilder out = new StringBuilder("-XX:+UseZGC");
		// Java 21 and 22 default to the older single-generation ZGC. Flags this JVM lacks are left
		// out, because an unknown flag also stops Java from starting.
		for (String name : List.of("ZGenerational", "UseCompactObjectHeaders", "AlwaysPreTouch", "UseStringDeduplication")) {
			Flag flag = flags.apply(name);
			if (flag != null && !flag.on() && !flag.chosen()) {
				out.append(" -XX:+").append(name);
			}
		}
		return out.toString();
	}
}
