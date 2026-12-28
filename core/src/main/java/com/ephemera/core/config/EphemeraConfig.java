package com.ephemera.core.config;

/**
 * Complete configuration schema for Ephemera.
 * Machine-scoped performance settings and cosmetic/visual settings are cleanly
 * separated so Aurora Client can later map profile-scoped visuals separately
 * from hardware-scoped engine toggles.
 */
public final class EphemeraConfig {
	public int schemaVersion = 1;

	// --- Terrain Rendering Engine ---
	public boolean terrainEngineEnabled = true;
	public boolean terrainMultiDraw = true;
	public boolean terrainDirectionalFaceCulling = true;
	public boolean terrainBitmaskMeshing = true;
	public boolean terrainFogOcclusion = true;
	public boolean terrainAsyncGraphUpdates = true;
	public boolean terrainFastOcclusionGraph = true;
	public boolean terrainAnimateOnlyVisibleTextures = true;
	public boolean terrainFastTranslucentSort = true;
	public boolean terrainPrefixSumBiomeBlend = true;
	public boolean terrainVulkanMeshShaders = true;
	public boolean terrainVulkanGpuCulling = true;
	// Mesh-shader terrain keeps SOLID/CUTOUT only as meshlets, without a second indexed copy.
	public boolean terrainDirectMeshlets = true;
	// Vulkan chunk staging in independently recycled slabs instead of one rotating buffer.
	public boolean terrainSlabStaging = true;
	public boolean terrainFastFrustumAndGrid = true;
	public int chunkBuilderThreads = 0; // 0 = automatic dedicated pool (up to 8 threads); 1-32 = dedicated chunk-build pool (applies on world reload)
	public int maxSectionUploadsPerFrameMs = 4;

	// --- Backend Dispatch Optimization (OpenGL + Native Vulkan) ---
	public boolean backendGlDispatchCache = true;
	public boolean backendGlNoErrorContext = true;
	public boolean backendVulkanDispatchCache = true;
	public boolean backendVulkanBufferViewCache = true;
	public boolean backendVulkanModernGpu = true;
	public VulkanLowLatencyMode backendVulkanLowLatency = VulkanLowLatencyMode.REFLEX;
	/** Prefer tear-free uncapped VK_PRESENT_MODE_MAILBOX_KHR over IMMEDIATE when VSync is off. */
	public boolean backendVulkanMailboxUncapped = true;
	// The settings screen and surface selector both see the live value. A save
	// triggered by another option must not make a display-specific workaround permanent.
	transient boolean mailboxAutoDisabled;

	public void disableMailboxForSession() {
		if (backendVulkanMailboxUncapped) {
			mailboxAutoDisabled = true;
			backendVulkanMailboxUncapped = false;
		}
	}

	public void confirmMailboxChoice() {
		mailboxAutoDisabled = false;
	}

	/** Opt in to VBlank-paced Latest Ready when VSync is off and Mailbox is unavailable. */
	public boolean backendVulkanTearFreeUncapped = false;
	/**
	 * Uncapped Vulkan frames (VSync off, no FPS cap, not Ultra or capture) keep three submits in
	 * flight and two swapchain images acquired ahead, so a late frame no longer stalls the next.
	 */
	public boolean backendVulkanThroughputQueue = true;
	/** Uncapped OpenGL frames keep three submits in flight instead of two. */
	public boolean backendGlThroughputQueue = true;
	/**
	 * Opt in to presenting and acquiring on a second Vulkan queue. Keep single-queue presentation
	 * by default for steadier frame times and compatibility with Radeon Anti-Lag 2.
	 * Uses a present-capable compute queue on uncapped IMMEDIATE/MAILBOX surfaces (skipped in Ultra
	 * or VSync modes, and cleanly disengages Radeon Anti-Lag 2); swapchain images are shared concurrently.
	 */
	public boolean backendVulkanDualQueuePresent = false;

	// --- Entity, Block Entity & Block State Culling ---
	public boolean entityOcclusionCulling = true;
	public boolean blockEntityOcclusionCulling = true;
	public boolean entityRendererDirectCache = true;
	public boolean blockEntityRendererDirectCache = true;
	/** Draws vanilla entity and block-entity models with one GPU-instanced draw per model and render type. */
	public boolean entityGpuInstancing = true;
	public boolean blockStateCulling = true;
	public LeavesCullingMode leavesCullingMode = LeavesCullingMode.DEPTH;
	public int leavesCullingDepth = 2;
	public boolean signTextBackfaceCulling = true;
	public boolean itemFrameCulling = true;
	public boolean paintingBackfaceCulling = true;
	public boolean weatherCulling = true;
	public boolean cloudFaceCulling = true;
	/** Do not draw things beyond the distances below, in blocks. */
	public boolean drawDistanceLimits = false;
	public int drawDistancePlayers = 64;
	public int drawDistanceMobs = 32;
	/** Dropped items, item frames, paintings and display entities. */
	public int drawDistanceDetails = 24;
	public int drawDistanceBlockEntities = 32;
	public int drawDistanceSignText = 16;
	public int drawDistanceNameTags = 48;
	public int drawDistanceParticles = 24;

	// --- GUI, HUD, Text & Immediate-Mode ---
	public boolean guiLayerIndexing = true;
	public boolean guiFastLtrText = true;
	public boolean guiMergeTextDecorations = true;
	public boolean guiFontAtlasResizing = true;
	public int guiFontAtlasSize = 1024;
	public boolean guiAnimatedItemBaking = true;
	public boolean guiGlintRateLimit = true;
	public int guiGlintFps = 60;
	public boolean guiSkipTextTranslucencySort = true;
	public boolean guiHudLayerReplay = true;
	public boolean guiHudFrameCache = false; // opt-in
	/** Lay the HUD out once per display refresh, not once per frame. */
	public boolean guiHudRefreshPacing = true;

	// --- Particles ---
	public boolean particleCulling = true;
	public boolean particleOcclusionCulling = true;
	public boolean particleLightmapCache = true;
	/** Snapshots vanilla particles once per tick and draws them GPU-instanced on the frames between ticks. */
	public boolean particleGpuInstancing = true;
	public int maxParticlesPerSheet = 16384;

	// --- Memory, Loading & Engine (FerriteCore / Lithium / ScalableLux / Krypton / BadOpt / RRLS) ---
	public boolean memoryCompactBlockStates = true;
	public boolean memoryFreeSpriteMipmaps = true;
	public boolean memoryDeduplicateShapes = true;
	public boolean memoryDeduplicateModels = true;
	public boolean memoryLeakGuard = true;
	public boolean memoryTrimNativeBuffers = true;
	public boolean loadingNonBlockingReload = true;
	public boolean loadingSkipTitleFade = true;
	public boolean loadingSkipLevelLoadDelay = true;
	public boolean loadingFastIpPing = true;
	/** Legacy setting retained for config compatibility. Concurrent class preloading is unsafe. */
	public boolean loadingParallelStartup = false;
	public boolean engineFastLighting = true;
	public boolean engineFastChunkLookup = true;
	public boolean engineFastCollisions = true;
	public boolean engineFastEntityLookup = true;
	public boolean engineFastPalettedStorage = true;
	public boolean engineDirectLocalChunkTransfer = true;
	/** Singleplayer: read more than four chunks at a time when there are processors for it. Costs FPS meanwhile. */
	public boolean engineParallelChunkLoading = false;
	/** Do not write a chunk back to disk just because it was read. */
	public boolean engineSkipUnchangedChunkSaves = true;
	public boolean engineFastWorldgenNoise = true;
	public boolean engineFastBiomeLookup = true;
	public boolean engineWorkerPriorityIsolation = true;
	public boolean engineLightmapCaching = true;
	public boolean engineSoundListenerThrottle = true;
	public boolean engineDebugHudCache = true;
	public boolean engineIdleShortCircuits = true;
	/** Run ambience, particle and texture ticks in the frames after the tick. */
	public boolean engineTickSpreading = true;
	public boolean networkFlushConsolidation = true;
	public boolean networkFastVarInt = true;

	// --- Frame Pacing & Consistency (cooperates automatically with Aurora Client) ---
	public boolean framePacerEnabled = true;
	public boolean framePacerLowLatency = true;
	public boolean framePacerPreTickInput = false;
	public boolean framePacerSubMsTimer = true;
	public boolean framePacerAdaptiveUploadBudget = true;
	public int framePacerSpinTailMicros = 500;
	/** Exact limits outside the vanilla slider's steps. Zero defers to the vanilla option. */
	public int extendedFpsLimit = 0;
	public boolean unfocusedFpsLimitEnabled = false;
	public int unfocusedFpsLimit = 30;

	// --- Display, Borderless Fullscreen & Streaming / Recording ---
	public boolean borderlessFlipOptimization = true;
	/** Fullscreen without exclusive mode, for versions where Minecraft has no option for it. */
	public boolean borderlessFullscreen = false;
	public boolean windowsLowLatencyRuntime = true;
	/** Dedicated Win32 off-thread GetRawInputBuffer mouse polling while grabbed (stands down for Ixeris). */
	public boolean windowsBufferedRawMouseInput = true;
	/** Opt-in fractional motion timing for Windows raw input and SDL. */
	public boolean windowsMouseResampling = false;
	/** Non-intrusive warning when sustained high mouse polling rates (>=2.5 kHz) correlate with input stalls. */
	public boolean highPollingRateWarning = true;
	public CaptureOptimizationMode captureOptimizationMode = CaptureOptimizationMode.AUTO;
	public CaptureFpsCapMode captureFpsCapMode = CaptureFpsCapMode.OFF;

	// --- Visual Improvements (Zero/Sub-0.05ms Overhead, Toggleable) ---
	public boolean visualSmoothFog = true;
	public boolean visualGradientDithering = true;
	public float visualDitherStrength = 1.0f;
	public boolean visualEnhancedAmbientOcclusion = true;
	public float visualAoStrength = 1.08f;
	public boolean visualSmoothChunkFade = true;
	public float visualChunkFadeDurationSeconds = 0.65f;
	public boolean visualSmoothEntityLighting = true;
	public boolean visualSmoothLightmap = true;
	public boolean visualSmoothThirdPersonCamera = true;
	public boolean visualSmoothEyeHeight = true;
	public boolean visualSmoothFov = true;
	public boolean visualDynamicLights = true;
	public int visualDynamicLightsUpdateIntervalMs = 50;
	public boolean visualHeldWorldLight = false;
	public float visualHeldWorldLightRadius = 8.5f;
	public float visualHeldWorldLightStrength = 0.85f;
	public boolean visualCrispMipmaps = true;
	public int visualAnisotropicLevel = 4; // 0, 2, 4, 8, 16
	public boolean visualAtmosphericHorizon = true;
	public boolean visualUnderwaterClarity = false;

	// --- Diagnostics ---
	public boolean diagnosticsHudOverlay = false;
	/** Opt-in detailed frame timings. Stored in memory only. */
	public boolean stutterRecorder = false;
	/** Ctrl+Shift+Fn shortcuts. Zero leaves the command available only in Diagnostics. */
	public int performanceLogKey = 8;
	public int pinStutterKey = 7;
	/** Live color-coded frametime sparkline under the diagnostics HUD text. */
	public boolean diagnosticsHudGraph = true;
	public DiagnosticsHudCorner diagnosticsHudCorner = DiagnosticsHudCorner.TOP_LEFT;
	public DiagnosticsHudScale diagnosticsHudScale = DiagnosticsHudScale.AUTO;
	public boolean modStandDownEnabled = true;
	/** The one-time hint about smoother Java arguments has been shown. */
	public boolean javaSettingsHintShown = false;
	/** The automatic setup used last, a {@code SetupRules.Goal}, and how many steps lighter it became. */
	public String setupGoal = "";
	public int setupLighter = 0;

	public enum LeavesCullingMode {
		OFF,
		CHECK_SURROUNDING,
		DEPTH,
		FAST_OPAQUE
	}

	public enum CaptureOptimizationMode {
		OFF,
		AUTO,
		ON
	}

	public enum CaptureFpsCapMode {
		OFF,
		REFRESH_RATE,
		FPS_240,
		FPS_180,
		FPS_120,
		FPS_60
	}

	public enum VulkanLowLatencyMode {
		OFF,
		REFLEX,
		ULTRA
	}

	public enum DiagnosticsHudCorner {
		TOP_LEFT,
		TOP_RIGHT,
		BOTTOM_LEFT,
		BOTTOM_RIGHT
	}

	public enum DiagnosticsHudScale {
		AUTO,
		X0_5,
		X0_75,
		X1
	}
}
