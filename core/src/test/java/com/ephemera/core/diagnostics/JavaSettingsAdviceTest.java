package com.ephemera.core.diagnostics;

import com.ephemera.core.diagnostics.JavaSettingsAdvice.Flag;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class JavaSettingsAdviceTest {
	private static final long GB = 1L << 30;
	private static final Flag OFF = new Flag("false", false);
	private static final Flag ON = new Flag("true", false);

	/** What a Java 25 runtime reports when the launcher picks no collector. */
	private final Map<String, Flag> java25 = new HashMap<>(Map.of("UseG1GC", ON, "UseZGC", OFF,
		"MaxGCPauseMillis", new Flag("200", false), "UseCompactObjectHeaders", OFF,
		"AlwaysPreTouch", OFF, "UseStringDeduplication", OFF));

	private static String suggest(Map<String, Flag> flags, String... arguments) {
		return JavaSettingsAdvice.suggest(flags::get, List.of(arguments), "OpenJDK 64-Bit Server VM", 16, 4 * GB, 16 * GB);
	}

	@Test
	void suggestsOnlyFlagsTheRuntimeKnows() {
		assertEquals("-XX:+UseZGC -XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication",
			suggest(java25, "-Xmx4G"));
		Map<String, Flag> java21 = new HashMap<>(java25);
		java21.remove("UseCompactObjectHeaders");
		java21.put("ZGenerational", OFF);
		assertEquals("-XX:+UseZGC -XX:+ZGenerational -XX:+AlwaysPreTouch -XX:+UseStringDeduplication", suggest(java21));
		java21.put("ZGenerational", ON);
		assertEquals("-XX:+UseZGC -XX:+AlwaysPreTouch -XX:+UseStringDeduplication", suggest(java21));
	}

	@Test
	void neverAddsASecondCollector() {
		java25.put("UseG1GC", new Flag("true", true));
		assertNull(suggest(java25), "G1 was requested; adding ZGC would stop Java from starting");
		java25.put("UseG1GC", OFF);
		assertNull(suggest(java25), "Another collector is running");
		java25.put("UseZGC", new Flag("true", true));
		assertNull(suggest(java25), "ZGC is already on");
		assertNull(suggest(Map.of()), "Not HotSpot");
	}

	@Test
	void leavesDeliberateTuningAlone() {
		assertNull(suggest(java25, "-XX:+UnlockExperimentalVMOptions", "-XX:G1NewSizePercent=20"));
		assertNull(suggest(java25, "-XX:-G1UseAdaptiveIHOP"));
		java25.put("UseZGC", new Flag("false", true));
		assertNull(suggest(java25), "ZGC was turned off");
		java25.put("UseZGC", OFF);
		java25.put("MaxGCPauseMillis", new Flag("50", true));
		assertNull(suggest(java25));
	}

	@Test
	void needsACapablePcAndARuntimeWithZgc() {
		String vm = "OpenJDK 64-Bit Server VM";
		assertNull(JavaSettingsAdvice.suggest(java25::get, List.of(), vm, 4, 4 * GB, 16 * GB));
		assertNull(JavaSettingsAdvice.suggest(java25::get, List.of(), vm, 16, 2 * GB, 16 * GB));
		assertNull(JavaSettingsAdvice.suggest(java25::get, List.of(), vm, 16, 4 * GB, 6 * GB));
		assertNull(JavaSettingsAdvice.suggest(java25::get, List.of(), vm, 16, 12 * GB, 16 * GB));
		assertNull(JavaSettingsAdvice.suggest(java25::get, List.of(), vm + " Oracle GraalVM 25+37.1", 16, 4 * GB, 16 * GB));
		java25.remove("UseZGC");
		assertNull(suggest(java25));
	}
}
