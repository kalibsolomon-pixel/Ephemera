package com.ephemera.core.pacing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class VulkanTrialGuardTest {
	@TempDir Path config;

	@Test void onlyCleanOwnerCanRearmAfterShutdown() {
		var owner = new VulkanTrialGuard();
		var next = new VulkanTrialGuard();
		assertTrue(owner.arm(config, 1, 2));
		assertTrue(owner.arm(config, 1, 2));
		assertFalse(owner.arm(config, 1, 3));
		assertFalse(next.arm(config, 1, 2));
		next.finish(true);
		assertFalse(next.arm(config, 1, 2));
		owner.finish(true);
		assertTrue(next.arm(config, 1, 2));
		next.finish(false);
		next.finish(true);
		assertFalse(owner.arm(config, 1, 2));
		assertTrue(owner.arm(config, 1, 3));
		owner.finish(true);
	}

	@Test void failsClosedAndPreservesReplacement() throws IOException {
		var guard = new VulkanTrialGuard();
		assertFalse(guard.arm(config.resolve("missing"), 1, 2));
		assertTrue(guard.arm(config, 1, 2));
		try (var files = Files.list(config)) {
			Path marker = files.findFirst().orElseThrow();
			Files.writeString(marker, "replacement");
			guard.finish(true);
			assertEquals("replacement", Files.readString(marker));
		}
	}
}
