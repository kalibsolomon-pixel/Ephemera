package com.ephemera.core.config;

import com.ephemera.core.culling.DrawDistancePolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Atomic, corruption-safe JSON configuration loader/saver.
 */
public final class ConfigStore {
	public static final int CURRENT_SCHEMA_VERSION = 1;
	private static final Logger LOGGER = LoggerFactory.getLogger("EphemeraConfig");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().serializeNulls().create();
	private static final EphemeraConfig DEFAULTS = new EphemeraConfig();

	private final Path path;

	public ConfigStore(Path path) {
		this.path = path;
	}

	public EphemeraConfig load() {
		if (!Files.exists(path)) {
			EphemeraConfig defaults = new EphemeraConfig();
			save(defaults);
			return defaults;
		}
		try {
			String raw = Files.readString(path, StandardCharsets.UTF_8);
			if (raw.isBlank()) {
				return new EphemeraConfig();
			}
			EphemeraConfig parsed = GSON.fromJson(raw, EphemeraConfig.class);
			if (parsed == null) {
				return new EphemeraConfig();
			}
			migrate(parsed);
			sanitize(parsed);
			return parsed;
		} catch (Exception e) {
			Path backup = backupCorruptFile();
			if (backup != null) {
				LOGGER.warn("Failed to read {} (backed up to {}), using defaults: {}", path, backup, e.getMessage());
			} else {
				LOGGER.warn("Failed to read {}, using defaults: {}", path, e.getMessage());
			}
			return new EphemeraConfig();
		}
	}

	private Path backupCorruptFile() {
		try {
			if (!Files.exists(path)) {
				return null;
			}
			String baseName = path.getFileName().toString() + ".corrupt-" + System.currentTimeMillis();
			Path backup = path.resolveSibling(baseName);
			int suffix = 1;
			while (Files.exists(backup) && suffix < 100) {
				backup = path.resolveSibling(baseName + "-" + suffix++);
			}
			if (Files.exists(backup)) {
				backup = path.resolveSibling(baseName + "-" + System.nanoTime());
			}
			Files.move(path, backup, StandardCopyOption.REPLACE_EXISTING);
			return backup;
		} catch (IOException ex) {
			LOGGER.warn("Could not back up corrupt config {}: {}", path, ex.getMessage());
			return null;
		}
	}

	public void save(EphemeraConfig config) {
		migrate(config);
		sanitize(config);
		try {
			Path parent = path.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Path tmp = path.resolveSibling(path.getFileName().toString() + ".tmp");
			Object saved = config;
			if (config.mailboxAutoDisabled) {
				var snapshot = GSON.toJsonTree(config).getAsJsonObject();
				snapshot.addProperty("backendVulkanMailboxUncapped", true);
				saved = snapshot;
			}
			Files.writeString(tmp, GSON.toJson(saved) + "\n", StandardCharsets.UTF_8);
			try {
				Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Failed to save {}: {}", path, e.getMessage());
		}
	}

	/** Upgrades older persisted configs to {@link #CURRENT_SCHEMA_VERSION}. */
	public static void migrate(EphemeraConfig c) {
		if (c.schemaVersion < CURRENT_SCHEMA_VERSION) {
			c.schemaVersion = CURRENT_SCHEMA_VERSION;
		}
	}

	/** Clamps {@code value} to {@code [min, max]}, substituting {@code defaultValue} for NaN and clamping infinities. */
	public static float clampFinite(float value, float min, float max, float defaultValue) {
		if (Float.isNaN(value)) {
			return defaultValue;
		}
		if (value == Float.NEGATIVE_INFINITY) {
			return min;
		}
		if (value == Float.POSITIVE_INFINITY) {
			return max;
		}
		return Math.max(min, Math.min(max, value));
	}

	public static void sanitize(EphemeraConfig c) {
		if (c.schemaVersion < CURRENT_SCHEMA_VERSION) {
			c.schemaVersion = CURRENT_SCHEMA_VERSION;
		}
		if (c.leavesCullingMode == null) c.leavesCullingMode = EphemeraConfig.LeavesCullingMode.DEPTH;
		if (c.captureOptimizationMode == null) c.captureOptimizationMode = EphemeraConfig.CaptureOptimizationMode.AUTO;
		if (c.captureFpsCapMode == null) c.captureFpsCapMode = EphemeraConfig.CaptureFpsCapMode.OFF;
		if (c.backendVulkanLowLatency == null) c.backendVulkanLowLatency = EphemeraConfig.VulkanLowLatencyMode.REFLEX;
		if (c.performanceLogKey < 0 || c.performanceLogKey > 12) c.performanceLogKey = 8;
		if (c.pinStutterKey < 0 || c.pinStutterKey > 12) c.pinStutterKey = 7;
		if (c.performanceLogKey == c.pinStutterKey) c.pinStutterKey = 0;
		if (c.diagnosticsHudCorner == null) c.diagnosticsHudCorner = EphemeraConfig.DiagnosticsHudCorner.TOP_LEFT;
		if (c.diagnosticsHudScale == null) c.diagnosticsHudScale = EphemeraConfig.DiagnosticsHudScale.AUTO;
		if (c.setupGoal == null) c.setupGoal = "";
		c.setupLighter = Math.max(0, Math.min(3, c.setupLighter));
		c.leavesCullingDepth = Math.max(1, Math.min(4, c.leavesCullingDepth));
		c.drawDistancePlayers = DrawDistancePolicy.clamp(c.drawDistancePlayers);
		c.drawDistanceMobs = DrawDistancePolicy.clamp(c.drawDistanceMobs);
		c.drawDistanceDetails = DrawDistancePolicy.clamp(c.drawDistanceDetails);
		c.drawDistanceBlockEntities = DrawDistancePolicy.clamp(c.drawDistanceBlockEntities);
		c.drawDistanceSignText = DrawDistancePolicy.clamp(c.drawDistanceSignText);
		c.drawDistanceNameTags = DrawDistancePolicy.clamp(c.drawDistanceNameTags);
		c.drawDistanceParticles = DrawDistancePolicy.clamp(c.drawDistanceParticles);
		c.chunkBuilderThreads = Math.max(0, Math.min(32, c.chunkBuilderThreads));
		c.maxSectionUploadsPerFrameMs = Math.max(1, Math.min(32, c.maxSectionUploadsPerFrameMs));
		c.guiFontAtlasSize = Math.max(256, Math.min(4096, c.guiFontAtlasSize));
		c.guiGlintFps = Math.max(10, Math.min(240, c.guiGlintFps));
		c.maxParticlesPerSheet = Math.max(512, Math.min(65536, c.maxParticlesPerSheet));
		c.framePacerSpinTailMicros = Math.max(100, Math.min(3000, c.framePacerSpinTailMicros));
		c.extendedFpsLimit = com.ephemera.core.pacing.FrameRateLimitPolicy.sanitizeExtended(c.extendedFpsLimit);
		c.unfocusedFpsLimit = Math.max(5, Math.min(240, c.unfocusedFpsLimit));
		c.visualDitherStrength = clampFinite(c.visualDitherStrength, 0.0f, 2.0f, DEFAULTS.visualDitherStrength);
		c.visualAoStrength = clampFinite(c.visualAoStrength, 0.5f, 1.5f, DEFAULTS.visualAoStrength);
		c.visualChunkFadeDurationSeconds = clampFinite(c.visualChunkFadeDurationSeconds, 0.0f, 2.0f, DEFAULTS.visualChunkFadeDurationSeconds);
		c.visualDynamicLightsUpdateIntervalMs = Math.max(0, Math.min(100, c.visualDynamicLightsUpdateIntervalMs));
		c.visualHeldWorldLightRadius = com.ephemera.core.visuals.HeldWorldLightMath.clampRadius(c.visualHeldWorldLightRadius);
		c.visualHeldWorldLightStrength = com.ephemera.core.visuals.HeldWorldLightMath.clampStrength(c.visualHeldWorldLightStrength);
		c.visualAnisotropicLevel = switch (c.visualAnisotropicLevel) {
			case 0, 2, 4, 8, 16 -> c.visualAnisotropicLevel;
			default -> 4;
		};
	}
}
