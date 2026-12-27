package com.ephemera.mixin;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.Set;

/**
 * Client-side fail-soft mixin plugin with stand-down rules for third-party
 * performance/rendering mods when installed alongside Ephemera.
 */
public final class EphemeraClientMixinPlugin extends EphemeraCommonMixinPlugin {
	// These adapters accelerate Aurora releases that predate ObjectShare fast writes.
	private static final Set<String> LEGACY_AURORA_ADAPTERS = Set.of(
		"AuroraSdfCellMixin", "AuroraSdfInstanceFastMixin", "AuroraWorldLineFastMixin"
	);
	private static final Set<String> LEGACY_DXGI_MIXINS = Set.of(
		"GlCommandEncoderDxgiMixin", "GlDeviceDxgiSwapMixin",
		"RenderSystemDxgiSwapMixin", "WindowDxgiLifecycleMixin"
	);

	private static boolean auroraHasNativeBridge() {
		return FabricLoader.getInstance().isModLoaded("aurora")
			&& EphemeraClientMixinPlugin.class.getResource("/com/aurora/client/compat/EphemeraBridge.class") != null;
	}

	@Override
	public void postApply(String targetName, ClassNode target, String mixinName, IMixinInfo info) {
		super.postApply(targetName, target, mixinName, info);
		if ("com.ephemera.mixin.client.gui.HudScoreboardFastMixin".equals(mixinName)) {
			SidebarPipeline.link(target);
		}
	}

	@Override
	public void onLoad(String mixinPackage) {
		ensureErrorHandlerRegistered();
		// Terrain engine yields to Sodium when both are installed
		String[] terrainMixins = {
			"BlockModelLighterCacheFastMixin",
			"BlockTintCacheFastMixin",
			"ClientLevelTintBindMixin",
			"FrustumFastMixin",
			"LevelExtractorBlockEntityFastMixin",
			"LevelExtractorSectionUpdatesMixin",
			"LevelRendererTranslucentResortFastMixin",
			"RenderSectionRegionFastMixin",
			"RenderSectionReleaseMixin",
			"RotatingSectionStorageFastMixin",
			"SectionCopyFastMixin",
			"SectionTaskDynamicQueueMixin",
			"SectionTaskStateMixin",
			"LoadedChunkEpochMixin",
			"ChunkStorageEpochMixin",
			"LightColumnEpochMixin",
			"RenderRegionCacheMixin",
			"SectionDirtyStateEpochMixin",
			"SectionOcclusionGraphExecutorMixin",
			"SectionUpdateTrackerFastMixin",
			"RenderSectionEmergencyFlushMixin",
			"RenderSectionDirectMeshletMixin",
			"RenderSectionUploadInvoker",
			"StagingBufferHandleReleaseMixin",
			"UberGpuBufferHeapHysteresisMixin",
			"SectionOcclusionGraphDigestMixin",
			"SectionOcclusionGraphRayMarchMixin",
			"SectionOcclusionGraphFlatMixin",
			"ViewAreaStorageAccessor",
			"CompileTaskSpinParkMixin",
			"ResortTaskSpinParkMixin",
			"SingleVariantAccessor",
			"TerrainCompilePacingMixin",
			"TerrainBlockModelFeatureSpriteUseMixin",
			"TerrainChunkSectionsToRenderMixin",
			"TerrainCompiledSectionMeshMixin",
			"TerrainFluidStateModelSetAccessor",
			"TerrainFogRendererAccessor",
			"TerrainItemFeatureSpriteUseMixin",
			"TerrainLevelRendererChunkBatchMixin",
			"TerrainMovingBlockFeatureSpriteUseMixin",
			"TerrainRenderSectionFadeAccessor",
			"TerrainRenderSectionVertexSortingMixin",
			"TerrainSectionCompilerMixin",
			"TerrainSectionCompilerResultsMixin",
			"TerrainSectionRenderDispatcherMixin",
			"TerrainSectionUberBuffersAccessor",
			"TerrainSpriteAnimationStateMixin",
			"TerrainSpriteContentsMixin",
			"TerrainTextureAtlasMixin",
			"TerrainUberGpuBufferHeapAccessor",
			"TerrainUberGpuBufferMixin",
			"VertexSortingFastMixin",
			"VisGraphFastMixin",
			"WeightedVariantsAccessor"
		};
		for (String m : terrainMixins) {
			registerYield(m, "sodium");
		}
		for (String m : new String[] {"ArenaSectionMeshMixin", "ArenaSectionUploadMixin", "ArenaLevelRendererMixin", "ArenaDrawMixin",
				"ArenaDisposeMixin", "ArenaReservationMixin", "ArenaTaskOrderMixin", "ArenaMeshOrderMixin", "SectionSliceForgetMixin", "MultiDrawMixin"}) {
			registerYield(m, "sodium", "iris", "oculus", "vulkanmod", "canvas", "nvidium", "distanthorizons");
		}
		registerYield("CameraCullFrustumReuseMixin", "sodium", "iris", "oculus", "vulkanmod");

		// Blaze3D backend dispatch & fast native vertex writers
		registerYield("BaseGpuBufferSliceMixin", "vulkanmod");
		registerYield("FrontendRenderPassMixin", "sodium", "vulkanmod");
		registerYield("FrontendRenderPipelineMixin", "sodium", "vulkanmod");
		registerYield("DynamicGpuDataFastMixin", "vulkanmod");
		registerYield("DynamicGpuDataStorageMappedFastMixin", "vulkanmod");
		registerYield("PreparedRenderTypeDrawFastMixin", "vulkanmod", "immediatelyfast");
		registerYield("RenderTypeFeatureRendererPoolMixin", "vulkanmod", "immediatelyfast");
		registerYield("RenderTypeFeatureRendererPrepareIterMixin", "vulkanmod", "immediatelyfast");
		registerYield("RenderTypePrepareFastMixin", "vulkanmod");
		registerYield("SimpleFeatureRenderPhaseSortFastMixin", "vulkanmod", "immediatelyfast");
		registerYield("SimpleFeatureRenderPhaseSubmitsFastMixin", "vulkanmod", "immediatelyfast");
		registerYield("SubmitNodeStorageFastMixin", "vulkanmod", "immediatelyfast");
		registerYield("ByteBufferBuilderResultPoolMixin", "vulkanmod");
		registerYield("BufferBuilderDirectFinishMixin", "vulkanmod");
		registerYield("FrameGraphPassPoolMixin", "vulkanmod");
		registerYield("FrameGraphHandlePoolMixin", "vulkanmod");
		registerYield("FrameGraphVirtualResourceMixin", "vulkanmod");
		registerYield("MappableRingBufferDepthMixin", "vulkanmod");
		registerYield("GlSubmitDepthMixin", "sodium", "vulkanmod");
		registerYield("GlPersistentMappingDepthMixin", "sodium", "vulkanmod");
		registerYield("GlProgramSlotsMixin", "sodium", "vulkanmod");
		registerYield("GlCommandEncoderMixin", "sodium", "vulkanmod");
		registerYield("StagedWriteLeaseMixin", "sodium", "vulkanmod");
		registerYield("GlCoherentStorageMixin", "sodium", "vulkanmod");
		registerYield("GlDirectBufferFlushMixin", "sodium", "vulkanmod");
		registerYield("GlRenderPassMixin", "sodium", "vulkanmod");
		registerYield("StagedVertexBufferPoolMixin", "vulkanmod");
		registerYield("StagedVertexBufferDrawMixin", "vulkanmod");
		registerYield("StagedVertexBufferDrawPoolMixin", "vulkanmod");
		registerYield("StagedVertexBufferDrawVersionedMixin", "vulkanmod");
		registerYield("StagedVertexBufferEndDrawMixin", "vulkanmod");
		registerYield("StagedVertexBufferUploadMixin", "vulkanmod");
		registerYield("StagedVertexBufferBuilderPoolMixin", "vulkanmod");
		registerYield("StagedVertexBufferSortFastMixin", "vulkanmod");
		registerYield("FrameGraphResourcesMixin", "vulkanmod");
		registerYield("FeatureRendererMapFastMixin", "vulkanmod", "immediatelyfast");
		registerYield("FeatureRenderDispatcherPrepareFastMixin", "vulkanmod", "immediatelyfast");
		registerYield("RenderTypeScissorFastMixin", "vulkanmod", "immediatelyfast");
		registerYield("CommandEncoderRenderPassFastMixin", "vulkanmod");
		registerYield("InternalRenderPassMixin", "vulkanmod");
		registerYield("RenderPassDescriptorFastMixin", "vulkanmod");
		registerYield("PhaseSubmitGrouperPoolMixin", "vulkanmod");
		registerYield("PreparedFrameListRecycleMixin", "vulkanmod");
		registerYield("PreparedGroupSliceMixin", "vulkanmod");
		registerYield("BufferBuilderResetAccess", "vulkanmod");
		registerYield("TransientBlockAllocatorMixin", "vulkanmod");
		registerYield("GlFallbackMappingMixin", "vulkanmod");
		// Only newer Sodium versions redirect the same allocation retirement call.
		if (EphemeraClientMixinPlugin.class.getResource("/net/caffeinemc/mods/sodium/mixin/core/GlFallbackAllocatorMixin.class") != null) {
			registerYield("GlFallbackTransientMemoryMixin", "sodium", "vulkanmod");
		} else {
			registerYield("GlFallbackTransientMemoryMixin", "vulkanmod");
		}
		registerYield("GlIntelGen7BufferStorageMixin", "vulkanmod");
		registerYield("GlSamplerCacheMixin", "sodium", "vulkanmod");
		registerYield("GlStateManagerCacheMixin", "sodium", "vulkanmod");
		registerYield("GlSurfaceMixin", "vulkanmod");
		for (String m : LEGACY_DXGI_MIXINS) {
			registerYield(m, "vulkanmod");
		}
		registerYield("GpuSurfacePresentModeMixin", "vulkanmod");
		registerYield("MouseBufferedRawInputMixin", "ixeris");
		registerYield("SdlMotionEventMixin", "ixeris");
		registerYield("SdlMouseInputMixin", "ixeris");
		registerYield("GlTextureBindingAccess", "sodium", "vulkanmod");
		registerYield("GlTextureMixin", "sodium", "vulkanmod");
		registerYield("GpuDeviceCommandEncoderCacheMixin", "vulkanmod");
		registerYield("FrameBufferCacheMixin", "sodium", "vulkanmod");
		registerYield("SeparateVertexArrayCacheMixin", "sodium", "vulkanmod");
		registerYield("VertexArrayIdAccess", "sodium", "vulkanmod");
		registerYield("GlDeviceNoErrorMixin", "iris", "oculus", "vulkanmod");
		registerYield("MinecraftGlDebugOptionsMixin", "iris", "oculus", "vulkanmod");
		registerYield("WindowGlNoErrorMixin", "iris", "oculus", "vulkanmod");
		registerYield("GlDeviceTerrainPatchMixin", "sodium", "iris", "oculus", "vulkanmod");
		registerYield("GlProgramTerrainBatchMixin", "sodium", "iris", "oculus", "vulkanmod");
		for (String m : new String[] {
			"CommandEncoderBackendAccessor", "DestructionQueueFastMixin", "RenderPassBackendAccessor",
			"VulkanBackendMixin", "VulkanCommandEncoderMixin", "VulkanSubmitRetryMixin", "VulkanDevicePipelineCacheFastMixin",
			"VulkanDevicePipelineInvoker",
			"VulkanGpuSurfaceMixin", "VulkanInstanceMixin", "VulkanQueueMixin", "VulkanQueueSubmissionMixin",
			"VulkanSubmitDepthMixin", "VulkanRenderPipelineCacheMixin", "VulkanDevicePipelineCacheSaveMixin",
			"VulkanTransientMemoryMixin",
			"VulkanRenderPassMixin", "VulkanRenderPassFormatsMixin",
			"VulkanTextureBindingAccess", "VulkanBufferViewMixin", "VulkanDirectBufferMixin"
		}) {
			registerYield(m, "vulkanmod");
		}
		registerYield("DynamicUniformStorageMixin", "sodium", "iris", "oculus", "vulkanmod");
		registerYield("CountedUniformStorageMixin", "sodium", "iris", "oculus", "vulkanmod");
		for (String m : new String[] {
			"BufferBuilderAccess", "ByteBufferBuilderAccess", "BufferBuilderFastWriteMixin",
			"BlitRenderStateFastWriteMixin", "ColoredRectangleRenderStateFastWriteMixin",
			"ItemFeatureRendererFastMixin", "ItemStackRenderStateLazyLayersMixin", "ModelPartCubeFastWriteMixin", "PoseStackPoseAccess",
			"QuadParticleFastWriteMixin", "QuadParticleStorageAccess", "SheetedDecalFastWriteMixin", "SpriteCoordinateExpanderFastWriteMixin",
			"BakedSheetGlyphAccess", "GlyphEffectAccess",
			"BlockModelFeatureRendererFastMixin", "BlockModelRenderStatePlainMixin", "BlockStateModelWrapperPlainMixin",
			"MultiPartChildrenAccessor", "SingleVariantPartAccessor", "WeightedVariantListAccessor",
			"VertexRunBufferMixin", "VertexRunGlyphMixin", "VertexRunPairMixin", "VertexRunQuadMixin",
			"VertexRunSpriteMixin", "ItemQuadMixin", "ItemQuadRunMixin"
		}) {
			registerYield(m, "sodium", "iris", "oculus", "vulkanmod", "immediatelyfast");
		}
		registerYield("BakedSheetGlyphFastWriteMixin", "sodium", "iris", "oculus", "vulkanmod", "immediatelyfast");
		registerRequires("IrisPipelineLibraryMixin", "iris");
		for (String adapter : new String[]{"BobbyFakeChunkManagerMixin", "BobbyBlockEntityMixin"}) {
			registerRequires(adapter, "bobby");
			registerYield(adapter, "sodium", "iris", "vulkanmod", "nvidium", "distanthorizons");
		}
		registerRequires("AuroraMemoryCaptureMixin", "aurora");
		registerRequires("AuroraMemoryRecorderMixin", "aurora");
		for (String adapter : LEGACY_AURORA_ADAPTERS) {
			registerRequires(adapter, "aurora");
			registerYield(adapter, "sodium", "iris", "oculus", "vulkanmod", "immediatelyfast");
		}

		// Culling, shadows, particles & MoreCulling block states
		registerYield("EntityRendererCacheMixin", "badoptimizations");
		registerYield("EntityRendererStatePoolMixin",
			"entity_model_features", "entity_texture_features", "optifabric", "figura", "badoptimizations");
		registerYield("BlockEntityRenderDispatcherPoolMixin", "badoptimizations");
		registerYield("LivingEntityRendererLayersFastMixin",
			"entity_model_features", "entity_texture_features", "optifabric", "figura");
		registerYield("LivingEntityRenderStateHeadMixin",
			"entity_model_features", "entity_texture_features", "optifabric", "figura");
		registerYield("LivingEntityRendererHeadFastMixin",
			"entity_model_features", "entity_texture_features", "optifabric", "figura");
		registerYield("AvatarFlightDataMixin",
			"entity_model_features", "entity_texture_features", "optifabric", "figura");
		registerYield("HumanoidExtractFastMixin",
			"entity_model_features", "entity_texture_features", "optifabric", "figura");
		registerYield("ArmedEntityRenderStateFastMixin",
			"entity_model_features", "entity_texture_features", "optifabric", "figura");
		registerYield("ModelPartFastChildrenMixin", "entity_model_features", "entity_texture_features", "optifabric");
		registerYield("ModelPartTransformScratchMixin", "sodium", "entity_model_features", "optifabric");
		registerYield("RenderTypesEntityCacheMixin", "iris", "oculus");
		registerYield("EntityRendererFrustumFastMixin", "sodium", "entityculling", "badoptimizations");
		registerYield("LevelExtractorPlayerStateFastMixin", "badoptimizations");
		registerYield("LevelRendererTransientBlockCullMixin", "entityculling");
		registerYield("BlockEntityRendererCacheMixin", "badoptimizations");
		registerYield("ShadowGroundCacheMixin", "badoptimizations");
		registerYield("ClientChunkCacheShadowEpochMixin", "badoptimizations");
		registerYield("LevelLightEngineShadowEpochMixin", "badoptimizations");
		registerYield("ShadowFeatureRendererMixin", "badoptimizations");
		registerYield("EntityOcclusionMixin", "entityculling");
		registerYield("BlockEntityOcclusionMixin", "entityculling");
		registerYield("LeafBlockCullingMixin", "moreculling");
		registerYield("LeavesOpaqueFaceMixin", "moreculling");
		registerYield("SignTextCullingMixin", "moreculling");
		registerYield("DecorationCullingMixin", "entityculling", "moreculling");
		registerYield("WeatherCullingMixin", "moreculling");
		registerYield("CloudFaceCullingMixin", "moreculling");
		registerYield("ModelFeatureRendererScopeMixin",
			"entity_model_features", "entity_texture_features", "optifabric", "polytone",
			"sodium", "iris", "oculus", "vulkanmod", "immediatelyfast");
		registerYield("ModelFeatureRendererSpriteExpanderMixin",
			"entity_model_features", "entity_texture_features", "optifabric", "polytone",
			"sodium", "iris", "oculus", "vulkanmod", "immediatelyfast");
		// GPU-instanced models: scan, capture and draw hooks stand down together.
		for (String m : new String[] {"PreparedFrameAccessor", "FeatureRenderDispatcherInstancingMixin",
				"ModelFeatureRendererInstancingMixin", "RenderTypeFeatureRendererInstancingMixin", "FeatureRenderDispatcherModelsMixin"}) {
			registerYield(m, "entity_model_features", "entity_texture_features", "optifabric", "polytone",
				"sodium", "iris", "oculus", "vulkanmod", "immediatelyfast");
		}
		registerYield("QuadParticleFeatureRendererGpuMixin", "particle_core", "badoptimizations", "iris", "oculus", "vulkanmod");
		registerYield("ParticleOcclusionCacheMixin", "particle_core", "badoptimizations");
		registerYield("QuadParticleCullingMixin", "particle_core", "badoptimizations");
		registerYield("SingleQuadParticleRotationMixin", "particle_core", "badoptimizations");
		registerYield("ParticleLightmapMixin", "particle_core", "badoptimizations");
		registerYield("ParticleMoveFastMixin", "particle_core");
		registerYield("ParticleNoCollideMoveMixin", "particle_core");

		// GUI, text & animated item baking
		registerYield("GuiRenderStateMixin", "immediatelyfast", "modernui", "gnetum");
		registerYield("GuiRenderStateNodeMixin", "immediatelyfast", "modernui", "gnetum");
		registerYield("HudLayerReplayMixin", "immediatelyfast", "modernui", "caxton", "gnetum", "exordium");
		registerYield("TabListReplayMixin", "immediatelyfast", "modernui", "caxton", "gnetum", "exordium");
		registerYield("GuiRendererMixin", "immediatelyfast", "modernui");
		registerYield("GameRendererHudPaceMixin", "immediatelyfast", "modernui", "gnetum", "exordium", "vulkanmod");
		registerYield("GuiRendererHudPaceMixin", "immediatelyfast", "modernui", "gnetum", "exordium");
		registerYield("GuiRendererRetainedFrameMixin", "immediatelyfast", "modernui", "gnetum", "exordium", "vulkanmod");
		registerYield("StagedVertexBufferRetainMixin", "vulkanmod");
		registerYield("StagedVertexBufferPoolEndFrameMixin", "vulkanmod");
		registerYield("FormattedBidiReorderMixin", "modernui", "caxton");
		registerYield("FontPreparedTextBuilderMixin", "modernui", "caxton", "immediatelyfast");
		registerYield("FontTextureMixin", "modernui", "caxton", "immediatelyfast");
		registerYield("GlyphRenderStateFastMixin", "modernui", "caxton", "immediatelyfast");
		registerYield("GuiRendererTextBatchMixin", "immediatelyfast", "modernui", "caxton");
		registerYield("TextureSetupCacheMixin", "immediatelyfast");
		registerYield("GuiItemAtlasMixin", "immediatelyfast", "polytone");
		registerYield("AtlasSlotMixin", "immediatelyfast", "polytone");
		registerYield("DynamicAtlasAllocatorMixin", "immediatelyfast", "polytone");
		registerYield("TrackingItemStackRenderStateMixin", "immediatelyfast", "polytone");
		registerYield("GuiGraphicsExtractorMixin", "immediatelyfast", "gnetum", "polytone");
		registerYield("GuiGraphicsExtractorTooltipMixin", "immediatelyfast", "gnetum", "polytone");
		registerYield("AbstractContainerScreenTooltipMixin", "immediatelyfast");
		// Durability reads the GuiPatchSnapshot interface installed by the component map.
		for (String mixin : new String[] {"DataComponentPatchMixin", "PatchedDataComponentMapMixin", "ItemStackDurabilityFastMixin"}) {
			registerYield(mixin, "immediatelyfast", "gnetum", "polytone");
		}
		registerYield("FramerateLimitTrackerMixin", "dynamic_fps");

		// Client memory, lightmap, micro-optimizations & loading
		registerYield("SpriteContentsMixin", "ferritecore");
		registerYield("TextureAtlasMipMixin", "ferritecore");
		registerYield("QuadCollectionDedupMixin", "ferritecore", "modernfix");
		registerYield("ClientChunkCacheFastMixin", "sodium", "lithium", "radium", "canary", "c2me");
		registerYield("ClientChunkCacheStorageMixin", "sodium", "lithium", "radium", "canary", "c2me");
		registerYield("ClientLevelAnimateTickFastMixin", "lithium", "radium", "canary", "badoptimizations");
		registerYield("ClientLevelTickFastMixin", "lithium", "radium", "canary");
		registerYield("ClientLevelEntityTickMixin", "lithium", "radium", "canary");
		registerYield("LocalPlayerClearanceMixin", "lithium", "radium", "canary");
		registerYield("BubbleColumnSoundMixin", "badoptimizations");
		registerYield("MobClientTickFastMixin", "lithium", "radium", "canary");
		// Note: ByteBufferBuilderShrinkMixin, MinecraftMemoryGuardMixin, ModelManagerReloadMixin,
		// MinecraftFramePacingMixin, and FramerateLimiterPacingMixin intentionally cooperate alongside
		// Aurora Client (never yielding to Aurora; frame pacing coordinates via ephemera:frame_pacer).
		registerYield("LightmapMixin", "badoptimizations");
		registerYield("LightmapShaderReloadMixin", "badoptimizations");
		registerYield("LightmapExtractorZeroAllocRgbMixin", "badoptimizations");
		registerYield("DebugEntryMixin", "badoptimizations");
		// Replay renderers step ticks, packets and frames themselves.
		registerYield("MinecraftTickSpreadMixin", "asyncparticles", "replaymod", "flashback");
		registerYield("PacketProcessorBudgetMixin", "replaymod", "flashback");
		registerYield("PacketProcessorEntryAccess", "replaymod", "flashback");
		registerYield("MinecraftTaskPacingMixin", "replaymod", "flashback");
		registerYield("SoundEngineTickMixin", "badoptimizations");
		registerYield("SoundListenerMixin", "badoptimizations");
		registerYield("ToastIdleMixin", "badoptimizations");
		registerYield("TutorialIdleMixin", "badoptimizations");
		registerYield("DebugRendererIdleMixin", "badoptimizations");
		registerYield("FovIdleMixin", "badoptimizations");
		registerYield("LevelLoadDelayMixin", "rrls", "fastload");
		registerYield("TitleFadeMixin", "rrls", "fastload");
		registerYield("LoadingFadeMixin", "rrls", "fastload");
		registerYield("ReloadWaitMixin", "rrls", "fastload");
		registerYield("NumericAddressMixin", "fast-ip-ping");
		registerYield("ResolvedServerAddressFastMixin", "fast-ip-ping");
		registerYield("ServerNameResolverFastMixin", "fast-ip-ping");
		registerYield("ScreenEffectRendererFastMixin", "badoptimizations");
		registerYield("CameraFluidFastMixin", "badoptimizations");
		registerYield("LevelRendererOutlineFastMixin", "iris", "oculus", "vulkanmod");
		registerYield("SkyRendererBatchMixin", "aurora", "iris", "oculus", "vulkanmod", "sodium", "fabricskyboxes", "skyboxify", "polytone");
		registerYield("SkyRendererAccessor", "aurora", "iris", "oculus", "vulkanmod", "sodium", "fabricskyboxes", "skyboxify", "polytone");
		registerYield("TextureTransformFastMixin", "iris", "oculus", "optifabric");
		registerYield("PostChainDepthMixin", "iris", "oculus", "vulkanmod");

		// Window
		registerYield("WindowBorderlessMixin", "borderless-mining", "cubes-without-borders", "fullscreen-windowed");
		registerYield("WindowBorderlessFlipMixin", "borderless-mining", "cubes-without-borders", "fullscreen-windowed");

		// Visuals
		registerYield("BlockEntityLightMixin",
			"lambdynlights", "lambdynlights_api", "dynamiclights", "ryoamiclights", "sodiumdynamiclights", "lucent", "shimmer", "tschipcraft_dynamiclights", "optifabric");
		registerYield("EntityRendererLightMixin",
			"lambdynlights", "lambdynlights_api", "dynamiclights", "ryoamiclights", "sodiumdynamiclights", "lucent", "shimmer", "tschipcraft_dynamiclights", "optifabric");
		registerYield("EntityLightProbeFastMixin",
			"lambdynlights", "lambdynlights_api", "dynamiclights", "ryoamiclights", "sodiumdynamiclights", "lucent", "shimmer", "tschipcraft_dynamiclights", "optifabric");
		registerYield("CameraSmoothZoomMixin",
			"shouldersurfing", "freecam", "betterthirdperson", "cameraoverhaul", "camerautils");
		registerYield("CameraSmoothEyeHeightMixin",
			"shouldersurfing", "freecam", "betterthirdperson", "cameraoverhaul", "camerautils");
		registerYield("CameraSmoothFovMixin",
			"shouldersurfing", "freecam", "betterthirdperson", "cameraoverhaul", "camerautils");
		registerYield("GlobalSettingsUniformMixin",
			"sodium", "vulkanmod", "canvas", "nvidium", "optifabric",
			"lambdynlights", "lambdynlights_api", "dynamiclights", "ryoamiclights", "sodiumdynamiclights", "lucent", "shimmer", "tschipcraft_dynamiclights");
		registerYield("LevelRendererAnisotropyMixin",
			"sodium", "vulkanmod", "canvas", "nvidium", "optifabric");
	}

	@Override
	public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
		String simple = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
		// This version marks a contiguous, ascending column with no mutations between marks.
		if (("BobbyFakeChunkManagerMixin".equals(simple) || "BobbyBlockEntityMixin".equals(simple))
				&& !FabricLoader.getInstance().getModContainer("bobby")
				.map(mod -> mod.getMetadata().getVersion().getFriendlyString().equals("5.2.15+mc26.2"))
				.orElse(false)) {
			MixinHealth.recordStoodDown(simple, "unverified Bobby layout");
			return false;
		}
		// Only this Iris build is known to omit the offset grayscale text program.
		if ("IrisTextPipelineMixin".equals(simple) && !FabricLoader.getInstance().getModContainer("iris")
				.map(mod -> mod.getMetadata().getVersion().getFriendlyString().equals("1.11.4+mc26.2"))
				.orElse(false)) {
			MixinHealth.recordStoodDown(simple, "unaffected Iris version");
			return false;
		}
		if (LEGACY_AURORA_ADAPTERS.contains(simple) && auroraHasNativeBridge()) {
			MixinHealth.recordStoodDown(simple, "native fast-write bridge");
			return false;
		}
		if ("ClientChunkCacheFastMixin".equals(simple) && disabledViaProp.contains("ClientChunkCacheStorageMixin")) {
			MixinHealth.recordStoodDown(simple, "ClientChunkCacheStorageMixin disabled");
			return false;
		}
		if ("ItemStackDurabilityFastMixin".equals(simple) && disabledViaProp.contains("PatchedDataComponentMapMixin")) {
			MixinHealth.recordStoodDown(simple, "PatchedDataComponentMapMixin disabled");
			return false;
		}
		if ("CameraCullFrustumReuseMixin".equals(simple) && disabledViaProp.contains("FrustumFastMixin")) {
			MixinHealth.recordStoodDown(simple, "FrustumFastMixin disabled");
			return false;
		}
		if ("ParticleNoCollideMoveMixin".equals(simple) && disabledViaProp.contains("ParticleMoveFastMixin")) {
			MixinHealth.recordStoodDown(simple, "ParticleMoveFastMixin disabled");
			return false;
		}
		if ("RenderSetupFastMixin".equals(simple) && disabledViaProp.contains("RenderSetupTextureBindingAccess")) {
			MixinHealth.recordStoodDown(simple, "RenderSetupTextureBindingAccess disabled");
			return false;
		}
		if ("LivingEntityRenderStateHeadMixin".equals(simple) && disabledViaProp.contains("LivingEntityRendererHeadFastMixin")) {
			MixinHealth.recordStoodDown(simple, "LivingEntityRendererHeadFastMixin disabled");
			return false;
		}
		if ("CommandEncoderRenderPassFastMixin".equals(simple) && disabledViaProp.contains("RenderPassDescriptorFastMixin")) {
			MixinHealth.recordStoodDown(simple, "RenderPassDescriptorFastMixin disabled");
			return false;
		}
		if ("SkyRendererBatchMixin".equals(simple) && disabledViaProp.contains("SkyRendererAccessor")) {
			MixinHealth.recordStoodDown(simple, "SkyRendererAccessor disabled");
			return false;
		}
		if (("GlSubmitDepthMixin".equals(simple) || "GlPersistentMappingDepthMixin".equals(simple))
			&& disabledViaProp.contains("GlCommandEncoderMixin")) {
			MixinHealth.recordStoodDown(simple, "GlCommandEncoderMixin disabled");
			return false;
		}
		if (LEGACY_DXGI_MIXINS.contains(simple)) {
			for (String peer : LEGACY_DXGI_MIXINS) {
				if (disabledViaProp.contains(peer)) {
					MixinHealth.recordStoodDown(simple, peer + " disabled");
					return false;
				}
			}
		}
		return super.shouldApplyMixin(targetClassName, mixinClassName);
	}

	@Override
	protected boolean isConfigEnabled(String simpleName, EphemeraConfig cfg) {
		return switch (simpleName) {
			case "AuroraMemoryCaptureMixin" -> cfg.framePacerEnabled;
			case "AuroraMemoryRecorderMixin" -> cfg.networkFastVarInt;
			// Backend
			case "BaseGpuBufferSliceMixin", "FrontendRenderPassMixin", "FrontendRenderPipelineMixin",
				 "DynamicGpuDataFastMixin", "DynamicGpuDataStorageMappedFastMixin",
				 "PreparedRenderTypeDrawFastMixin", "RenderTypeFeatureRendererPoolMixin",
				 "DrawRunMixin", "GroupPreparedTypeMixin",
				 "RenderTypeFeatureRendererPrepareIterMixin", "RenderTypePrepareFastMixin",
				 "SimpleFeatureRenderPhaseSortFastMixin", "SimpleFeatureRenderPhaseSubmitsFastMixin",
				 "SubmitNodeStorageFastMixin" ->
				cfg.backendGlDispatchCache || cfg.backendVulkanDispatchCache || cfg.terrainVulkanMeshShaders;
			case "GlCommandEncoderMixin", "GlProgramSlotsMixin", "StagedWriteLeaseMixin", "GlCoherentStorageMixin", "GlDirectBufferFlushMixin", "GlRenderPassCloseMixin", "GlRenderPassMixin", "GlSamplerCacheMixin",
				 "GlStateManagerCacheMixin", "GlTextureBindingAccess",
				 "GlTextureMixin", "FrameBufferCacheMixin", "SeparateVertexArrayCacheMixin",
				 "VertexArrayIdAccess" -> cfg.backendGlDispatchCache;
			case "ByteBufferBuilderResultMixin", "ByteBufferBuilderResultPoolMixin", "ByteBufferBuilderValidInvoker",
				 "BufferBuilderDirectFinishMixin",
				 "StagedVertexBufferPoolMixin", "StagedVertexBufferDrawMixin",
				 "StagedVertexBufferDrawPoolMixin", "StagedVertexBufferDrawVersionedMixin",
				 "StagedVertexBufferEndDrawMixin", "StagedVertexBufferUploadMixin",
				 "StagedVertexBufferBuilderPoolMixin", "StagedVertexBufferSortFastMixin", "BufferBuilderResetAccess",
				 "GpuDeviceCommandEncoderCacheMixin",
				 "CommandEncoderRenderPassFastMixin", "InternalRenderPassMixin", "RenderPassDescriptorFastMixin", "FeatureRendererMapFastMixin",
				 "FeatureRenderDispatcherPrepareFastMixin", "RenderTypeScissorFastMixin",
				 "FrameGraphPassPoolMixin", "FrameGraphResourcesMixin", "PhaseSubmitGrouperPoolMixin", "PreparedFrameListRecycleMixin", "PreparedGroupSliceMixin" ->
				cfg.backendGlDispatchCache || cfg.backendVulkanModernGpu;
			case "TransientBlockAllocatorMixin" ->
				cfg.backendVulkanModernGpu || cfg.terrainVulkanMeshShaders;
			// Ring sizes are fixed at load; the deeper wait itself is chosen per submit.
			case "MappableRingBufferDepthMixin" -> cfg.backendVulkanThroughputQueue || cfg.backendGlThroughputQueue;
			case "VulkanSubmitDepthMixin" ->
				cfg.backendVulkanThroughputQueue && (cfg.backendVulkanModernGpu || cfg.terrainVulkanMeshShaders);
			// Needs GlCommandEncoderMixin's awaitSubmit, which indexes fences by the ring length.
			case "GlSubmitDepthMixin", "GlPersistentMappingDepthMixin" ->
				cfg.backendGlThroughputQueue && cfg.backendGlDispatchCache;
			case "GlDeviceNoErrorMixin", "MinecraftGlDebugOptionsMixin", "WindowGlNoErrorMixin" -> cfg.backendGlNoErrorContext;
			case "VulkanRenderPassMixin", "VulkanTextureBindingAccess", "VulkanDevicePipelineInvoker" ->
				// 26.3 drops VulkanBufferViewMixin and caches buffer views inside this mixin instead;
				// on 26.2 the buffer-view cache must not drag in pass coalescing when dispatch caching is off.
				cfg.backendVulkanDispatchCache || cfg.terrainVulkanMeshShaders || (!IS_MC_26_2 && cfg.backendVulkanBufferViewCache);
			case "VulkanBackendMixin", "VulkanCommandEncoderMixin", "VulkanSubmitRetryMixin", "VulkanDevicePipelineCacheFastMixin",
				 "VulkanGpuSurfaceMixin", "VulkanQueueMixin", "VulkanQueueSubmissionMixin", "VulkanTransientMemoryMixin",
				 "VulkanRenderPassFormatsMixin",
				 "CommandEncoderBackendAccessor", "RenderPassBackendAccessor" ->
				cfg.backendVulkanModernGpu || cfg.terrainVulkanMeshShaders;
			case "VulkanBufferViewMixin", "VulkanDirectBufferMixin" -> cfg.backendVulkanBufferViewCache;
			case "BufferBuilderAccess", "ByteBufferBuilderAccess", "BufferBuilderFastWriteMixin",
				 "BlitRenderStateFastWriteMixin", "ColoredRectangleRenderStateFastWriteMixin",
				 "ChestLidMixin", "ItemFeatureRendererFastMixin", "ItemStackRenderStateLazyLayersMixin",
				 "LivingEntityRendererLayersFastMixin", "LivingEntityRotationMixin",
				 "ItemInHandRotationMixin", "ItemTransformRotationMixin",
				 "ModelFeatureRendererScopeMixin",
				 "ModelFeatureRendererSpriteExpanderMixin", "ModelPartCubeFastWriteMixin", "PoseStackPoseAccess", "PoseStackPoseFastMixin",
				 "QuadParticleFastWriteMixin", "QuadParticleStorageAccess", "SheetedDecalFastWriteMixin", "SpriteCoordinateExpanderFastWriteMixin",
				 "BakedSheetGlyphAccess", "GlyphEffectAccess", "BakedSheetGlyphFastWriteMixin",
				 "BlockModelFeatureRendererFastMixin", "BlockModelRenderStatePlainMixin", "BlockStateModelWrapperPlainMixin",
				 "MultiPartChildrenAccessor", "SingleVariantPartAccessor", "WeightedVariantListAccessor",
				 "VertexRunBufferMixin", "VertexRunGlyphMixin", "VertexRunPairMixin", "VertexRunQuadMixin",
				 "VertexRunSpriteMixin", "ItemQuadMixin", "ItemQuadRunMixin",
				 "SkyRendererBatchMixin", "SkyRendererAccessor",
				 "AuroraSdfCellMixin", "AuroraSdfInstanceFastMixin", "AuroraWorldLineFastMixin" ->
				cfg.backendGlDispatchCache || cfg.backendVulkanDispatchCache;

			// Client engine / memory / loading
			case "SpriteContentsMixin", "TextureAtlasMipMixin" -> cfg.memoryFreeSpriteMipmaps;
			case "ClientChunkCacheFastMixin", "ClientChunkCacheStorageMixin", "ClientLevelAnimateTickFastMixin", "ClientLevelTickFastMixin" -> cfg.engineFastChunkLookup;
			case "ClientLevelEntityTickMixin" -> IS_MC_26_2 && cfg.engineFastChunkLookup && cfg.engineFastEntityLookup;
			case "ParticleMoveFastMixin", "ParticleNoCollideMoveMixin", "LocalPlayerClearanceMixin" -> cfg.engineFastCollisions;
			case "MobClientTickFastMixin", "BubbleColumnSoundMixin" -> cfg.engineIdleShortCircuits;
			case "QuadCollectionDedupMixin" -> cfg.memoryDeduplicateModels;
			case "ByteBufferBuilderShrinkMixin" -> cfg.memoryTrimNativeBuffers;
			// Always on: releases previous-world references even when the full sweep is disabled.
			case "MinecraftMemoryGuardMixin" -> true;
			case "InventoryWarmupMixin" -> cfg.guiLayerIndexing;
			// GUI model caching can be enabled at runtime, even with both memory options off.
			case "ModelManagerReloadMixin" -> true;
			case "LightmapMixin", "LightmapShaderReloadMixin" -> cfg.engineLightmapCaching;
			case "DebugEntryMixin" -> cfg.engineDebugHudCache;
			case "SoundListenerMixin" -> cfg.engineSoundListenerThrottle;
			case "ToastIdleMixin", "TutorialIdleMixin", "DebugRendererIdleMixin", "FovIdleMixin",
				 "SimpleGizmoCollectorFastMixin", "LevelRendererGizmoFastMixin", "LevelRendererOutlineFastMixin",
				 "RenderTypesEntityCacheMixin", "CameraFluidFastMixin",
				 "MobRendererNameTagFastMixin", "RangeSelectItemModelFastMixin",
				 "SoundEngineTickMixin" -> cfg.engineIdleShortCircuits;
			case "LevelLoadDelayMixin" -> cfg.loadingSkipLevelLoadDelay;
			case "TitleFadeMixin" -> cfg.loadingSkipTitleFade;
			case "LoadingFadeMixin", "ReloadWaitMixin" -> cfg.loadingNonBlockingReload;
			// Even one background class load can invert Knot's per-class lock and
			// Mixin's transformer lock during native bootstrap. Ignore old opt-ins.
			case "StartupBeginMixin", "CrashReportPreloadMixin" -> false;
			case "NumericAddressMixin", "ResolvedServerAddressFastMixin", "ServerNameResolverFastMixin" -> cfg.loadingFastIpPing;
			case "CameraCullFrustumReuseMixin", "FrustumFastMixin", "RotatingSectionStorageFastMixin", "LevelExtractorBlockEntityFastMixin",
				 "LevelRendererTranslucentResortFastMixin",
				 "EntityRendererFrustumFastMixin", "SectionCopyFastMixin", "RenderSectionRegionFastMixin",
				 "RenderSectionReleaseMixin" -> cfg.terrainFastFrustumAndGrid;
			case "SectionOcclusionGraphExecutorMixin" -> cfg.terrainAsyncGraphUpdates;
			case "SectionOcclusionGraphFlatMixin", "ViewAreaStorageAccessor" ->
				cfg.terrainFastOcclusionGraph && cfg.terrainAsyncGraphUpdates && cfg.terrainFastFrustumAndGrid;
			case "GuiRendererDrawAccessMixin", "GuiRendererRetainedFrameMixin", "StagedVertexBufferPoolEndFrameMixin" ->
				cfg.guiHudFrameCache || cfg.guiHudRefreshPacing;
			case "GameRendererHudPaceMixin", "GuiRendererHudPaceMixin", "HudDrawMixin", "CameraProjectionUseMixin",
				 "CameraRotationUseMixin", "GameRendererProjectionUseMixin" -> cfg.guiHudRefreshPacing;
			case "StagedVertexBufferRetainMixin" ->
				cfg.guiHudFrameCache || cfg.guiHudRefreshPacing || cfg.backendGlDispatchCache || cfg.backendVulkanModernGpu;

			// Keep terrain, culling, gui, visuals & UI mixins live-toggleable at runtime!
			default -> true;
		};
	}
}
