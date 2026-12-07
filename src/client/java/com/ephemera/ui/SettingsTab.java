package com.ephemera.ui;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.FrameMetrics;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.memory.MemoryPressurePolicy;
import com.ephemera.api.EphemeraVisibilityProvider;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.visuals.DynamicLightTracker;
import com.ephemera.visuals.HeldWorldLightTracker;
import com.ephemera.visuals.VisualsDiagnostics;
import com.ephemera.visuals.VisualsRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/** The pages of the settings screen, in sidebar order, and the rows each one shows. */
enum SettingsTab {
	GENERAL("general", Group.MINECRAFT),
	QUALITY("quality", Group.MINECRAFT),
	PACING("pacing", Group.EPHEMERA),
	RENDERING("rendering", Group.EPHEMERA),
	CULLING("culling", Group.EPHEMERA),
	VISUALS("visuals", Group.EPHEMERA),
	INTERFACE("interface", Group.EPHEMERA),
	ENGINE("engine", Group.EPHEMERA),
	DIAGNOSTICS("diagnostics", Group.EPHEMERA);

	enum Group {
		MINECRAFT,
		EPHEMERA;

		String titleKey() {
			return "ephemera.group." + name().toLowerCase(Locale.ROOT);
		}
	}

	private static final List<Integer> ATLAS_SIZES = List.of(256, 512, 1024, 2048, 4096);
	private static final List<Integer> PARTICLE_CAPS = List.of(512, 1024, 2048, 4096, 8192, 16384, 32768, 65536);
	private static final List<Integer> ANISOTROPY = List.of(0, 2, 4, 8, 16);

	final String id;
	final Group group;

	SettingsTab(String id, Group group) {
		this.id = id;
		this.group = group;
	}

	String titleKey() {
		return "ephemera.tab." + id;
	}

	String shortKey() {
		return "ephemera.tab." + id + ".short";
	}

	String subtitleKey() {
		return "ephemera.tab." + id + ".subtitle";
	}

	List<SettingRow> rows(EphemeraConfig c, VanillaVideoOptions vanilla) {
		List<SettingRow> r = new ArrayList<>();
		switch (this) {
			case GENERAL -> vanilla.general(r);
			case QUALITY -> vanilla.quality(r);
			case PACING -> pacing(r, c);
			case RENDERING -> rendering(r, c);
			case CULLING -> culling(r, c);
			case VISUALS -> visuals(r, c);
			case INTERFACE -> gui(r, c);
			case ENGINE -> engine(r, c);
			case DIAGNOSTICS -> diagnostics(r, c);
		}
		return r;
	}

	/** Everything that decides when a frame reaches the screen: pacer, Vulkan latency, window path, capture. */
	private static void pacing(List<SettingRow> r, EphemeraConfig c) {
		r.add(new SettingRow.Header("ephemera.section.pacing"));
		toggles(r, c, "framePacerEnabled", "framePacerLowLatency", "framePacerSubMsTimer", "framePacerAdaptiveUploadBudget");
		r.add(slider(c, "framePacerSpinTailMicros", 100, 3000, 50, v -> v.intValue() + " us").enabledWhen(() -> c.framePacerEnabled));
		r.add(new SettingRow.Header("ephemera.section.vulkanPresent"));
		r.add(choice(c, "backendVulkanLowLatency", List.of(EphemeraConfig.VulkanLowLatencyMode.values()), m -> switch (m) {
			case OFF -> "Off (Max FPS)";
			case REFLEX -> "Reflex (Recommended)";
			case ULTRA -> "Ultra (1-Frame)";
		}));
		toggles(r, c, "backendVulkanMailboxUncapped");
		r.add(new SettingRow.Header("ephemera.section.windowsInput"));
		toggles(r, c, "borderlessFlipOptimization", "windowsLowLatencyRuntime", "windowsBufferedRawMouseInput");
		r.add(new SettingRow.Header("ephemera.section.capture"));
		r.add(choice(c, "captureOptimizationMode", List.of(EphemeraConfig.CaptureOptimizationMode.values()), SettingsTab::title));
		r.add(choice(c, "captureFpsCapMode", List.of(EphemeraConfig.CaptureFpsCapMode.values()), m -> switch (m) {
			case OFF -> "Off";
			case REFRESH_RATE -> "Refresh Rate";
			default -> m.name().substring(4) + " fps";
		}));
		r.add(new SettingRow.Header("ephemera.section.background"));
		toggles(r, c, "unfocusedFpsLimitEnabled");
		r.add(slider(c, "unfocusedFpsLimit", 5, 240, 5, v -> v.intValue() + " fps").enabledWhen(() -> c.unfocusedFpsLimitEnabled));
	}

	private static void rendering(List<SettingRow> r, EphemeraConfig c) {
		r.add(new SettingRow.Header("ephemera.section.backend"));
		toggles(r, c, "backendGlDispatchCache", "backendGlNoErrorContext", "backendVulkanDispatchCache",
			"backendVulkanBufferViewCache", "backendVulkanModernGpu");
		r.add(new SettingRow.Header("ephemera.section.terrainEngine"));
		toggles(r, c, "terrainEngineEnabled", "terrainMultiDraw", "terrainDirectionalFaceCulling", "terrainBitmaskMeshing",
			"terrainCompactVertexFormat", "terrainFogOcclusion", "terrainAsyncGraphUpdates", "terrainAnimateOnlyVisibleTextures",
			"terrainFastTranslucentSort", "terrainPrefixSumBiomeBlend", "terrainVulkanMeshShaders", "terrainVulkanGpuCulling");
		r.add(new SettingRow.Header("ephemera.section.chunkBuilding"));
		r.add(slider(c, "chunkBuilderThreads", 0, 32, 1, v -> v.intValue() == 0 ? "Auto" : v.intValue() + " threads"));
		r.add(slider(c, "maxSectionUploadsPerFrameMs", 1, 32, 1, v -> v.intValue() + " ms"));
	}

	private static void gui(List<SettingRow> r, EphemeraConfig c) {
		r.add(new SettingRow.Header("ephemera.section.gui"));
		toggles(r, c, "guiLayerIndexing", "guiFastLtrText", "guiMergeTextDecorations", "guiSkipTextTranslucencySort", "guiHudFrameCache");
		r.add(new SettingRow.Header("ephemera.section.fontAtlas"));
		toggles(r, c, "guiFontAtlasResizing");
		r.add(choice(c, "guiFontAtlasSize", ATLAS_SIZES, v -> v + " px"));
		r.add(new SettingRow.Header("ephemera.section.items"));
		toggles(r, c, "guiAnimatedItemBaking", "guiGlintRateLimit");
		r.add(slider(c, "guiGlintFps", 10, 240, 5, v -> v.intValue() + " fps").enabledWhen(() -> c.guiGlintRateLimit));
	}

	private static void culling(List<SettingRow> r, EphemeraConfig c) {
		r.add(new SettingRow.Header("ephemera.section.occlusion"));
		toggles(r, c, "entityOcclusionCulling", "blockEntityOcclusionCulling", "entityRendererDirectCache", "blockEntityRendererDirectCache");
		r.add(new SettingRow.Header("ephemera.section.blocks"));
		toggles(r, c, "blockStateCulling");
		r.add(choice(c, "leavesCullingMode", List.of(EphemeraConfig.LeavesCullingMode.values()),
			m -> m.name().charAt(0) + m.name().substring(1).toLowerCase(Locale.ROOT).replace('_', ' ')));
		r.add(slider(c, "leavesCullingDepth", 1, 4, 1, v -> v.intValue() + " blocks")
			.enabledWhen(() -> c.leavesCullingMode == EphemeraConfig.LeavesCullingMode.DEPTH));
		r.add(new SettingRow.Header("ephemera.section.faces"));
		toggles(r, c, "signTextBackfaceCulling", "itemFrameCulling", "paintingBackfaceCulling", "weatherCulling", "cloudFaceCulling");
		r.add(new SettingRow.Header("ephemera.section.particles"));
		toggles(r, c, "particleCulling", "particleOcclusionCulling", "particleLightmapCache", "particleAsyncTick");
		r.add(choice(c, "maxParticlesPerSheet", PARTICLE_CAPS, v -> String.format(Locale.ROOT, "%,d", v)));
	}

	private static void engine(List<SettingRow> r, EphemeraConfig c) {
		r.add(new SettingRow.Header("ephemera.section.memory"));
		toggles(r, c, "memoryCompactBlockStates", "memoryFreeSpriteMipmaps", "memoryDeduplicateShapes",
			"memoryDeduplicateModels", "memoryLeakGuard", "memoryTrimNativeBuffers");
		r.add(new SettingRow.Header("ephemera.section.loading"));
		toggles(r, c, "loadingNonBlockingReload", "loadingSkipTitleFade", "loadingSkipLevelLoadDelay", "loadingFastIpPing");
		r.add(new SettingRow.Header("ephemera.section.engine"));
		toggles(r, c, "engineFastMath", "engineFastLighting", "engineFastChunkLookup", "engineFastCollisions",
			"engineFastEntityLookup", "engineLightmapCaching", "engineSoundListenerThrottle", "engineDebugHudCache",
			"engineIdleShortCircuits", "networkFlushConsolidation", "networkFastVarInt");
		r.add(new SettingRow.Header("ephemera.section.compat"));
		toggles(r, c, "modStandDownEnabled");
	}

	private static void visuals(List<SettingRow> r, EphemeraConfig c) {
		r.add(new SettingRow.Header("ephemera.section.atmosphere"));
		toggles(r, c, "visualSmoothFog", "visualGradientDithering");
		r.add(slider(c, "visualDitherStrength", 0.0, 2.0, 0.05, v -> String.format(Locale.ROOT, "x%.2f", v))
			.enabledWhen(() -> c.visualGradientDithering));
		toggles(r, c, "visualAtmosphericHorizon", "visualUnderwaterClarity");
		r.add(new SettingRow.Action("reloadShaders", () -> Minecraft.getInstance().reloadResourcePacks()));
		r.add(new SettingRow.Header("ephemera.section.lighting"));
		toggles(r, c, "visualDynamicLights");
		r.add(slider(c, "visualDynamicLightsUpdateIntervalMs", 0, 100, 4, v -> v.intValue() + " ms")
			.enabledWhen(() -> c.visualDynamicLights));
		toggles(r, c, "visualHeldWorldLight");
		r.add(slider(c, "visualHeldWorldLightRadius", 4.0, 12.0, 0.5, v -> String.format(Locale.ROOT, "%.1f blocks", v))
			.enabledWhen(() -> c.visualHeldWorldLight));
		r.add(slider(c, "visualHeldWorldLightStrength", 0.25, 1.0, 0.05, v -> String.format(Locale.ROOT, "%.0f%%", v.doubleValue() * 100.0))
			.enabledWhen(() -> c.visualHeldWorldLight));
		toggles(r, c, "visualEnhancedAmbientOcclusion");
		r.add(slider(c, "visualAoStrength", 0.5, 1.5, 0.02, v -> String.format(Locale.ROOT, "%.2f", v))
			.enabledWhen(() -> c.visualEnhancedAmbientOcclusion));
		r.add(new SettingRow.Header("ephemera.section.terrainVisuals"));
		toggles(r, c, "visualSmoothChunkFade");
		r.add(slider(c, "visualChunkFadeDurationSeconds", 0.0, 2.0, 0.05, v -> String.format(Locale.ROOT, "%.2f s", v))
			.enabledWhen(() -> c.visualSmoothChunkFade));
		toggles(r, c, "visualCrispMipmaps");
		r.add(choice(c, "visualAnisotropicLevel", ANISOTROPY, v -> v == 0 ? "Off" : v + "x"));
		r.add(new SettingRow.Header("ephemera.section.blockLook"));
		toggles(r, c, "visualSmoothBiomeBlending", "visualBetterLeavesShading", "visualBetterGrass", "visualCleanGlassBorders");
	}

	private static void diagnostics(List<SettingRow> r, EphemeraConfig c) {
		r.add(new SettingRow.Header("ephemera.section.live"));
		r.add(new SettingRow.Stat("ephemera.stat.backend", VisualsDiagnostics::backendName, () -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.fps", () -> {
			FrameMetrics.Snapshot s = VisualsDiagnostics.snapshot();
			return s.samples() == 0 ? "..." : String.format(Locale.ROOT, "%.0f avg / %d now", s.avgFps(), Minecraft.getInstance().getFps());
		}, () -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.median", () -> ms(VisualsDiagnostics.snapshot().medianMs()), () -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.onePercentLow", () -> fps(VisualsDiagnostics.snapshot().onePercentLowFps()),
			() -> lowColor(VisualsDiagnostics.snapshot().onePercentLowFps())));
		r.add(new SettingRow.Stat("ephemera.stat.pointOnePercentLow", () -> fps(VisualsDiagnostics.snapshot().pointOnePercentLowFps()),
			() -> lowColor(VisualsDiagnostics.snapshot().pointOnePercentLowFps())));
		r.add(new SettingRow.Stat("ephemera.stat.p99", () -> ms(VisualsDiagnostics.snapshot().p99Ms()), () -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.pacer", EphemeraPacerRuntime::statusLine, () -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.lowLatency", () -> RenderPlatform.vulkanLowLatencyLabel(c.backendVulkanLowLatency),
			() -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.capture", CaptureOptimizationService::statusLabel,
			() -> CaptureOptimizationService.isCaptureActive() ? UiTheme.GOOD : UiTheme.TEXT_DIM));
		r.add(new SettingRow.Stat("ephemera.stat.windowsRuntime", Win32DisplayRuntime::diagnosticsSummary, () -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.memorySaved", () -> {
			MemoryPressurePolicy.Snapshot mem = MemoryPressurePolicy.snapshot();
			double mb = (mem.reclaimedNativeBytes() + mem.reclaimedHeapEstimateBytes()) / (1024.0 * 1024.0);
			return String.format(Locale.ROOT, "%.1f MB · %,d dedup · %d sweeps", mb, mem.dedupSavedObjects(),
				mem.worldUnloadSweeps() + mem.resourceReloadSweeps());
		}, () -> UiTheme.GOOD));
		r.add(new SettingRow.Header("ephemera.section.culling"));
		r.add(new SettingRow.Stat("ephemera.stat.visibleSections", () -> count(provider() == null ? -1 : provider().visibleSectionCount()), () -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.occludedEntities", () -> count(provider() == null ? -1 : provider().occludedEntityCount()), () -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.occludedBlockEntities", () -> count(provider() == null ? -1 : provider().occludedBlockEntityCount()), () -> UiTheme.TEXT));
		r.add(new SettingRow.Header("ephemera.section.health"));
		r.add(new SettingRow.Stat("ephemera.stat.mixins", MixinHealth::summary, () -> MixinHealth.hasAnyFailure() ? UiTheme.BAD : UiTheme.GOOD));
		r.add(new SettingRow.Stat("ephemera.stat.failedMixins", () -> names(MixinHealth.failed().keySet()),
			() -> MixinHealth.hasAnyFailure() ? UiTheme.BAD : UiTheme.TEXT_DIM));
		r.add(new SettingRow.Stat("ephemera.stat.shaderPack", () -> VisualsRuntime.externalShadersActive() ? "Active (visuals stand down)" : "None",
			() -> VisualsRuntime.externalShadersActive() ? UiTheme.WARN : UiTheme.TEXT_DIM));
		r.add(new SettingRow.Stat("ephemera.stat.dynamicLights", () -> VisualsRuntime.dynamicLights() ? DynamicLightTracker.emitterCount() + " emitters" : "Off",
			() -> UiTheme.TEXT));
		r.add(new SettingRow.Stat("ephemera.stat.heldWorldLight", () -> {
			String stoodDown = VisualsRuntime.heldWorldLightStandDownReason();
			if (stoodDown != null) {
				return "Stood down (" + stoodDown + ")";
			}
			if (!VisualsRuntime.heldWorldLight()) {
				return "Off";
			}
			return HeldWorldLightTracker.isEmitting() ? "Active (emitting)" : "Ready (no held light)";
		}, () -> VisualsRuntime.heldWorldLightStandDownReason() != null ? UiTheme.WARN : (VisualsRuntime.heldWorldLight() ? UiTheme.GOOD : UiTheme.TEXT_DIM)));
		r.add(new SettingRow.Header("ephemera.section.overlay"));
		toggles(r, c, "diagnosticsHudOverlay");
	}

	/**
	 * Option and action rows from every page whose label, description, section, or page name holds
	 * every word of {@code query}, under one header per page. {@code matches} receives each page's count.
	 */
	static List<SettingRow> search(String query, EphemeraConfig c, VanillaVideoOptions vanilla, Map<SettingsTab, Integer> matches) {
		String[] words = query.toLowerCase(Locale.ROOT).trim().split("\\s+");
		List<SettingRow> results = new ArrayList<>();
		for (SettingsTab tab : values()) {
			String page = Component.translatable(tab.titleKey()).getString();
			String section = "";
			List<SettingRow> found = new ArrayList<>();
			for (SettingRow row : tab.rows(c, vanilla)) {
				if (row instanceof SettingRow.Header header) {
					section = header.title.getString();
				} else if (row.title() != null && matchesAll(words, page, section, row.title().getString(),
					row.description() == null ? "" : row.description().getString())) {
					found.add(row);
				}
			}
			if (!found.isEmpty()) {
				results.add(new SettingRow.Header(Component.translatable(tab.titleKey())));
				results.addAll(found);
				matches.put(tab, found.size());
			}
		}
		return results;
	}

	private static boolean matchesAll(String[] words, String... fields) {
		String haystack = String.join(" ", fields).toLowerCase(Locale.ROOT);
		for (String word : words) {
			if (!haystack.contains(word)) {
				return false;
			}
		}
		return true;
	}

	private static void toggles(List<SettingRow> rows, EphemeraConfig c, String... fields) {
		for (String f : fields) {
			rows.add(new SettingRow.Toggle(new Binding.Config<>(c, f, v -> v ? "On" : "Off")));
		}
	}

	private static <T> SettingRow choice(EphemeraConfig c, String field, List<T> values, Function<T, String> format) {
		return new SettingRow.Choice<>(new Binding.Config<>(c, field, format), values);
	}

	private static SettingRow slider(EphemeraConfig c, String field, double min, double max, double step, Function<Number, String> format) {
		Binding.Config<Number> binding = new Binding.Config<>(c, field, format);
		boolean integer = binding.get() instanceof Integer;
		return new SettingRow.Slider<>(binding, SettingRow.SliderModel.range(min, max, step, integer), false);
	}

	private static String title(Enum<?> value) {
		return value.name().charAt(0) + value.name().substring(1).toLowerCase(Locale.ROOT).replace('_', ' ');
	}

	private static EphemeraVisibilityProvider provider() {
		return VisualsDiagnostics.visibility();
	}

	private static String ms(double v) {
		return v <= 0.0 ? "..." : String.format(Locale.ROOT, "%.2f ms", v);
	}

	private static String fps(double v) {
		return v <= 0.0 ? "..." : String.format(Locale.ROOT, "%.0f fps", v);
	}

	private static String count(int v) {
		return v < 0 ? "n/a" : String.format(Locale.ROOT, "%,d", v);
	}

	private static String names(java.util.Collection<String> values) {
		return values.isEmpty() ? "none" : String.join(", ", values);
	}

	private static int lowColor(double fps) {
		if (fps <= 0.0) {
			return UiTheme.TEXT_DIM;
		}
		return fps >= 60.0 ? UiTheme.GOOD : fps >= 30.0 ? UiTheme.WARN : UiTheme.BAD;
	}
}
