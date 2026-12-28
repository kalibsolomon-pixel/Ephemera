package com.ephemera.core.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class ConfigStoreTest {
	@Test
	void dualQueuePresentationRequiresOptInAndKeepsExistingChoices(@TempDir Path dir) throws Exception {
		Path path = dir.resolve("ephemera.json");
		ConfigStore store = new ConfigStore(path);
		assertFalse(store.load().backendVulkanDualQueuePresent);
		Files.writeString(path, "{}");
		EphemeraConfig config = store.load();
		assertFalse(config.backendVulkanDualQueuePresent);
		assertTrue(config.windowsBufferedRawMouseInput);
		config.backendVulkanDualQueuePresent = true;
		store.save(config);
		assertTrue(store.load().backendVulkanDualQueuePresent);
	}

	@Test
	void removedOptionsAreIgnoredAndDroppedOnSave(@TempDir Path dir) throws Exception {
		Path path = dir.resolve("ephemera.json");
		Files.writeString(path, """
			{"engineFastMath": true, "engineFastChunkLookup": false}
			""");
		ConfigStore store = new ConfigStore(path);
		EphemeraConfig config = store.load();
		assertFalse(config.engineFastChunkLookup);
		store.save(config);
		assertFalse(Files.readString(path).contains("engineFastMath"));
		assertFalse(store.load().engineFastChunkLookup);
	}

	@Test
	void corruptJsonIsBackedUpPreservingOriginalBytes(@TempDir Path dir) throws Exception {
		Path cfgPath = dir.resolve("ephemera.json");
		String broken = "{ \"visualAoStrength\": 1.2, BROKEN";
		Files.writeString(cfgPath, broken, StandardCharsets.UTF_8);

		ConfigStore store = new ConfigStore(cfgPath);
		EphemeraConfig loaded = store.load();
		assertNotNull(loaded);
		assertEquals(1.08f, loaded.visualAoStrength, 1e-6f);

		List<Path> backups;
		try (var stream = Files.list(dir)) {
			backups = stream.filter(p -> p.getFileName().toString().startsWith("ephemera.json.corrupt-")).toList();
		}
		assertEquals(1, backups.size(), "Corrupt config must be backed up instead of silently overwritten");
		assertEquals(broken, Files.readString(backups.get(0), StandardCharsets.UTF_8));

		// Saving defaults afterwards writes a fresh valid config without disturbing the backup.
		store.save(loaded);
		assertTrue(Files.exists(cfgPath));
		assertEquals(broken, Files.readString(backups.get(0), StandardCharsets.UTF_8));
	}

	@Test
	void nanAndInfinityFloatsAreSanitizedAndSaveNeverThrows(@TempDir Path dir) throws Exception {
		Path cfgPath = dir.resolve("ephemera.json");
		String json = """
			{
			  "visualAoStrength": NaN,
			  "visualDitherStrength": Infinity,
			  "visualChunkFadeDurationSeconds": -Infinity,
			  "visualHeldWorldLightRadius": NaN,
			  "visualHeldWorldLightStrength": NaN
			}
			""";
		Files.writeString(cfgPath, json, StandardCharsets.UTF_8);

		ConfigStore store = new ConfigStore(cfgPath);
		EphemeraConfig loaded = store.load();
		assertEquals(1.08f, loaded.visualAoStrength, 1e-6f);
		assertEquals(2.0f, loaded.visualDitherStrength, 1e-6f);
		assertEquals(0.0f, loaded.visualChunkFadeDurationSeconds, 1e-6f);
		assertTrue(Float.isFinite(loaded.visualHeldWorldLightRadius));
		assertTrue(Float.isFinite(loaded.visualHeldWorldLightStrength));

		assertDoesNotThrow(() -> store.save(loaded));
		EphemeraConfig reloaded = store.load();
		assertEquals(1.08f, reloaded.visualAoStrength, 1e-6f);
	}

	@Test
	void unknownEnumAndBlankFileFallBackToDefaults(@TempDir Path dir) throws Exception {
		Path cfgPath = dir.resolve("ephemera.json");
		Files.writeString(cfgPath, "   \n  ", StandardCharsets.UTF_8);
		ConfigStore store = new ConfigStore(cfgPath);
		EphemeraConfig blank = store.load();
		assertEquals(EphemeraConfig.LeavesCullingMode.DEPTH, blank.leavesCullingMode);

		Files.writeString(cfgPath, "{\"leavesCullingMode\":\"UNKNOWN_MODE\",\"diagnosticsHudScale\":\"TINY\",\"schemaVersion\":0}", StandardCharsets.UTF_8);
		EphemeraConfig unknownEnum = store.load();
		assertEquals(EphemeraConfig.LeavesCullingMode.DEPTH, unknownEnum.leavesCullingMode);
		assertEquals(EphemeraConfig.DiagnosticsHudScale.AUTO, unknownEnum.diagnosticsHudScale);
		assertEquals(ConfigStore.CURRENT_SCHEMA_VERSION, unknownEnum.schemaVersion);
	}

	@Test
	void mailboxRecoveryDoesNotOverwritePlayerPreference(@TempDir Path dir) {
		var store = new ConfigStore(dir.resolve("ephemera.json"));
		var config = store.load();
		config.disableMailboxForSession();
		config.extendedFpsLimit = 237;
		store.save(config);
		assertFalse(config.backendVulkanMailboxUncapped);
		assertTrue(store.load().backendVulkanMailboxUncapped);
		assertEquals(237, store.load().extendedFpsLimit);

		config.backendVulkanMailboxUncapped = true;
		config.confirmMailboxChoice();
		config.backendVulkanMailboxUncapped = false;
		config.disableMailboxForSession();
		store.save(config);
		assertFalse(store.load().backendVulkanMailboxUncapped);
	}

	@Test
	void preservesSubRefreshCapAcrossRestarts(@TempDir Path dir) {
		ConfigStore store = new ConfigStore(dir.resolve("ephemera.json"));
		var settings = new EphemeraConfig();
		settings.extendedFpsLimit = 237;
		store.save(settings);
		assertEquals(237, store.load().extendedFpsLimit);
	}

	@Test
	void saveAndLoadRoundTripsEveryField(@TempDir Path dir) throws Exception {
		Path cfgPath = dir.resolve("ephemera.json");
		ConfigStore store = new ConfigStore(cfgPath);
		EphemeraConfig expected = new EphemeraConfig();
		expected.visualSmoothFog = false;
		expected.visualAoStrength = 1.24f;
		expected.visualDitherStrength = 0.75f;
		expected.visualChunkFadeDurationSeconds = 1.15f;
		expected.visualSmoothEntityLighting = false;
		expected.visualSmoothLightmap = false;
		expected.visualSmoothThirdPersonCamera = false;
		expected.visualSmoothEyeHeight = false;
		expected.visualSmoothFov = false;
		expected.visualHeldWorldLight = true;
		expected.visualAnisotropicLevel = 16;
		expected.extendedFpsLimit = 300;
		expected.diagnosticsHudCorner = EphemeraConfig.DiagnosticsHudCorner.BOTTOM_RIGHT;
		expected.diagnosticsHudScale = EphemeraConfig.DiagnosticsHudScale.X0_75;

		store.save(expected);
		EphemeraConfig actual = store.load();

		for (Field f : EphemeraConfig.class.getDeclaredFields()) {
			if (Modifier.isStatic(f.getModifiers())) {
				continue;
			}
			assertEquals(f.get(expected), f.get(actual), "Mismatch on field " + f.getName());
		}
	}
}
