package com.ephemera.startup;

import com.ephemera.EphemeraCommon;
import net.minecraft.util.datafix.DataFixers;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Uses idle processor cores while the game starts. The main thread loads several thousand classes one
 * after the other, each read from a jar, passed through Mixin and verified. Background threads load
 * the same classes in the same order (see {@code tools/startup_classes.py}) a little ahead of it.
 *
 * <p>The list starts with the library classes that game classes extend. The main thread loads those
 * first, so that a background thread waiting for Mixin never holds a class that code running inside
 * Mixin, such as another mod's plugin, could be waiting for.
 *
 * <p>Loading does not run any code of a class, so nothing starts in a different order. The one class
 * that is also initialized early is {@code DataFixers}, which builds a table from its own data while
 * the main thread unpacks native libraries.
 */
public final class StartupWarmup {
	private static final String CLASSES = "/ephemera-startup-classes.txt";
	private static boolean begun;

	private StartupWarmup() {}

	/** Leaves room for the main thread and the JIT compiler. More than two do not finish sooner. */
	static int threads(int processors) {
		return processors < 4 ? 0 : processors < 8 ? 1 : 2;
	}

	/** At the first line of the game. */
	public static void begin() {
		if (begun) return;
		begun = true;
		int threads = threads(Runtime.getRuntime().availableProcessors());
		if (threads == 0 || !EphemeraCommon.config().loadingParallelStartup) return;
		String[] names = classes();
		ClassLoader loader = StartupWarmup.class.getClassLoader();
		int libraries = Arrays.asList(names).indexOf("");
		for (int i = 0; i < libraries; i++) load(names[i], false, loader);
		AtomicInteger next = new AtomicInteger(libraries + 1);
		for (int i = 0; i < threads; i++) {
			boolean first = i == 0;
			start("Ephemera-Startup-" + i, () -> {
				if (first) load(DataFixers.class.getName(), true, loader);
				for (int at; (at = next.getAndIncrement()) < names.length; ) {
					load(names[at], false, loader);
				}
			});
		}
	}

	/** Runs {@code work}, which nothing waits for, beside the main thread. */
	public static void aside(Runnable work) {
		if (threads(Runtime.getRuntime().availableProcessors()) == 0 || !EphemeraCommon.config().loadingParallelStartup) {
			work.run();
		} else {
			start("Ephemera-CrashReportPreload", work);
		}
	}

	private static void load(String name, boolean initialize, ClassLoader loader) {
		try {
			Class.forName(name, initialize, loader);
		} catch (ClassNotFoundException | LinkageError e) {
			// Another version or mod changed it. The game reports it if it needs the class itself.
			EphemeraCommon.LOGGER.debug("Not loaded ahead: {}", name, e);
		}
	}

	static String[] classes() {
		try (InputStream in = StartupWarmup.class.getResourceAsStream(CLASSES)) {
			if (in == null) return new String[0];
			return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().toArray(String[]::new);
		} catch (IOException e) {
			EphemeraCommon.LOGGER.warn("No list of startup classes", e);
			return new String[0];
		}
	}

	private static void start(String name, Runnable work) {
		Thread thread = new Thread(work, name);
		thread.setDaemon(true);
		thread.start();
	}
}
