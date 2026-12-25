package com.ephemera.mixin;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fail-soft, stand-down-aware mixin plugin for common (client+server) optimizations.
 * Supports -Dephemera.mixin.disable=NameA,NameB for controlled ABBA benchmarking.
 */
public class EphemeraCommonMixinPlugin implements IMixinConfigPlugin {
	protected final Set<String> disabledViaProp = parseDisabledProp();
	protected final Map<String, List<String>> yieldRules = new HashMap<>();
	protected final Map<String, String> requiresRules = new HashMap<>();
	private static final Set<String> MC_26_2_ONLY = Set.of(
		"EntityFluidTrackerMixin"
	);
	protected static final boolean IS_MC_26_2 = FabricLoader.getInstance()
		.getModContainer("minecraft")
		.map(c -> c.getMetadata().getVersion().getFriendlyString().startsWith("26.2"))
		.orElse(true);

	protected static Set<String> parseDisabledProp() {
		String raw = System.getProperty("ephemera.mixin.disable", "");
		if (raw.isBlank()) {
			return Collections.emptySet();
		}
		Set<String> out = new HashSet<>();
		for (String part : raw.split(",")) {
			String trimmed = part.trim();
			if (!trimmed.isEmpty()) {
				out.add(trimmed);
			}
		}
		return out;
	}

	protected void registerYield(String mixinSimpleName, String... ownerModIds) {
		yieldRules.put(mixinSimpleName, Arrays.asList(ownerModIds));
	}

	protected void registerRequires(String mixinSimpleName, String requiredModId) {
		requiresRules.put(mixinSimpleName, requiredModId);
	}

	protected boolean isConfigEnabled(String simpleName, EphemeraConfig cfg) {
		return switch (simpleName) {
			case "BlockStateCacheMixin", "BlockStateMixin", "StateHolderMixin", "BlocksInterningTrimMixin" -> cfg.memoryCompactBlockStates || cfg.memoryDeduplicateShapes;
			case "BlockShapeMixin", "ArrayVoxelShapeMixin", "VoxelShapeHashMixin" -> cfg.memoryDeduplicateShapes;
			case "ChunkModuloMixin", "LevelChunkIndexMixin", "LevelRandValueAccess", "SectionStateMixin", "FluidAccess", "FluidStateFastMixin",
				 "FlowingFluidFastMixin", "EntityFluidInteractionFastMixin", "EntityFluidTrackerMixin",
				 "LegacyRandomSourceAccessor", "ServerChunkCacheFastMixin", "ServerLevelTickChunkFastMixin" -> cfg.engineFastChunkLookup;
			case "CubeVoxelShapeFastMixin", "BlockCollisionsFastMixin", "BlockGetterFastMixin", "CollisionGetterFastMixin", "EntityFastTickMixin",
				 "InsideBlockEffectCollectorFastMixin", "ServerLevelFastChunkLookupMixin" -> cfg.engineFastCollisions;
			case "EntityEquipmentFastMixin", "EntitySectionStorageFastMixin", "LevelDragonPartsFastMixin",
				 "TrackedEntityFastMixin", "LeavesBlockFastMixin" -> cfg.engineFastEntityLookup;
			case "SimpleBitStorageFastMixin", "LinearPaletteFastMixin", "PalettedContainerCopyInvoker",
				 "PalettedContainerFastMixin", "PalettedContainerDataCowMixin", "ChunkSectionSaveMixin", "PackedLongArrayMixin" -> cfg.engineFastPalettedStorage;
			case "AquiferFastMixin", "BlenderFastMixin", "BlendingDataFastMixin", "BulkSectionAccessFastMixin", "CubicSplineFastMixin",
				 "DensityFunctionsAp2FastMixin", "GradientNoiseFastMixin", "ImprovedNoiseFastMixin",
				 "MaterialColumnFastMixin", "MaterialRuleContextPoolMixin", "MaterialSystemFastMixin",
				 "OreFeatureFastMixin", "OreVeinifierFastMixin", "PerlinNoiseFastMixin",
				 "PlacedFeatureFastMixin", "RandomStatePoolMixin", "SmearedPerlinNoiseFastMixin",
				 "SurfaceColumnFastMixin", "SurfaceSystemFastMixin", "OreVeinRuleFastMixin",
				 "VerticalGradientFastMixin", "XoroshiroPositionalFastMixin",
				 "DensityShiftAIdentityMixin", "DensityShiftBIdentityMixin", "DensityShiftIdentityMixin",
				 "DensityHolderHolderIdentityMixin", "DensityMappedIdentityMixin",
				 "DensityMarkerIdentityMixin", "DensityMulOrAddIdentityMixin", "DensityNoiseIdentityMixin",
				 "DensityShiftedNoiseIdentityMixin",
				 "DensityFindTopSurfaceIdentityMixin", "DensityIntervalSelectIdentityMixin",
				 "DensitySplineIdentityMixin", "SplineCoordinateIdentityMixin",
				 "FeaturePlacementFastMixin", "FeaturePlacerFastMixin", "PlacementFilterShouldPlaceAccessor",
				 "HeightRangePlacementAccessor", "RandomOffsetPlacementAccessor", "RepeatingPlacementInvoker",
				 "BeardifierFastMixin", "NoiseChunkFastMixin", "NoiseChunkCloseMixin", "NoiseInterpolatorAccess", "NoiseSliceMixin",
				 "SurfaceRulesSequenceFastMixin", "SurfaceRuleBuilderMixin",
				 "AnyOfRuleTestFastMixin", "ChunkGeneratorBiomePoolMixin", "MultiNoiseBiomeSourcePoolMixin",
				 "SamplerContextCacheCellAccessor", "SamplerContextCloseMixin",
				 "StateTestingPredicateFastMixin", "MonsterRoomFeatureFastMixin" -> cfg.engineFastWorldgenNoise;
			case "BiomeManagerFastMixin", "ClimateRTreeFastMixin", "ClimateRTreeNodeFastMixin" -> cfg.engineFastBiomeLookup;
			case "ChunkHolderLightMixin", "ChunkInhabitedTimeMixin", "ChunkLightFlagMixin", "ChunkResaveMixin", "ChunkTicksChangedMixin", "ChunkUpgradeMarkMixin", "LitChunkFlagMixin",
				 "ServerLightUpdatesMixin", "SilentChunkChangesMixin", "StructureReferenceMixin" -> cfg.engineSkipUnchangedChunkSaves;
			case "StructureRingsMixin" -> cfg.engineParallelChunkLoading;
			case "ChunkTaskPriorityQueueAccessor", "ChunkTicketBacklogMixin", "ChunkTicketThrottleMixin" -> cfg.engineParallelChunkLoading;
			case "UtilWorkerPriorityMixin" -> cfg.engineWorkerPriorityIsolation;
			case "ChunkSkyLightSourcesMixin", "LightChunkCacheMixin", "LightPacketOwnershipMixin", "LightSectionCacheMixin", "LightWorkMixin",
				 "LayerLightSectionStorageFastMixin",
				 "BlockLightMapCopyMixin", "SkyLightMapCopyMixin" -> cfg.engineFastLighting;
			case "ConnectionFlushMixin" -> cfg.networkFlushConsolidation;
			case "Utf8StringFastMixin", "VarIntFastMixin", "VarLongFastMixin" -> cfg.networkFastVarInt;
			case "GizmosCollectorAccess", "GizmosPoolMixin", "GizmosTemporaryCollectionMixin",
				 "LivingEntityDirtyAttributesMixin", "AttributeMapFastMixin",
				 "EntityCustomNameCacheMixin", "SynchedEntityDataCustomNameMixin" -> cfg.engineIdleShortCircuits;
			default -> true;
		};
	}

	private static final AtomicBoolean ERROR_HANDLER_REGISTERED = new AtomicBoolean(false);

	protected static void ensureErrorHandlerRegistered() {
		if (ERROR_HANDLER_REGISTERED.compareAndSet(false, true)) {
			try {
				Mixins.registerErrorHandlerClass(EphemeraMixinErrorHandler.class.getName());
			} catch (Throwable ignored) {
				// Mixin environment unavailable (e.g. direct unit tests).
			}
		}
	}

	@Override
	public void onLoad(String mixinPackage) {
		ensureErrorHandlerRegistered();
		registerYield("BlockStateCacheMixin", "ferritecore");
		registerYield("BlockStateMixin", "ferritecore");
		registerYield("StateHolderMixin", "ferritecore");
		registerYield("ArrayVoxelShapeMixin", "ferritecore");
		registerYield("VoxelShapeHashMixin", "ferritecore", "lithium", "radium", "canary");
		registerYield("BlockShapeMixin", "ferritecore", "lithium", "radium", "canary");
		registerYield("ChunkModuloMixin", "lithium", "radium", "canary");
		registerYield("LevelChunkIndexMixin", "lithium", "radium", "canary");
		registerYield("SectionStateMixin", "lithium", "radium", "canary");
		registerYield("FluidAccess", "lithium", "radium", "canary");
		registerYield("FluidStateFastMixin", "lithium", "radium", "canary");
		registerYield("FlowingFluidFastMixin", "lithium", "radium", "canary");
		registerYield("EntityFluidInteractionFastMixin", "lithium", "radium", "canary");
		registerYield("EntityFluidTrackerMixin", "lithium", "radium", "canary");
		registerYield("EntityEquipmentFastMixin", "lithium", "radium", "canary");
		registerYield("LivingEntityDirtyAttributesMixin", "lithium", "radium", "canary");
		registerYield("AttributeMapFastMixin", "lithium", "radium", "canary");
		registerYield("EntityCustomNameCacheMixin", "lithium", "radium", "canary");
		registerYield("SynchedEntityDataCustomNameMixin", "lithium", "radium", "canary");
		registerYield("CubeVoxelShapeFastMixin", "lithium", "radium", "canary", "moonrise");
		registerYield("BlockCollisionsFastMixin", "lithium", "radium", "canary", "moonrise");
		registerYield("BlockGetterFastMixin", "lithium", "radium", "canary", "moonrise");
		registerYield("CollisionGetterFastMixin", "lithium", "radium", "canary", "moonrise");
		registerYield("EntityFastTickMixin", "lithium", "radium", "canary", "moonrise");
		registerYield("InsideBlockEffectCollectorFastMixin", "lithium", "radium", "canary");
		registerYield("ServerLevelFastChunkLookupMixin", "lithium", "radium", "canary", "moonrise");
		registerYield("ServerLevelTickChunkFastMixin", "lithium", "radium", "canary");
		registerYield("LevelRandValueAccess", "lithium", "radium", "canary");
		registerYield("LeavesBlockFastMixin", "lithium", "radium", "canary");
		registerYield("EntitySectionStorageFastMixin", "lithium", "radium", "canary", "vmp", "moonrise");
		registerYield("LevelDragonPartsFastMixin", "lithium", "radium", "canary", "vmp");
		registerYield("TrackedEntityFastMixin", "lithium", "radium", "canary", "vmp", "moonrise");
		registerYield("ServerChunkCacheFastMixin", "lithium", "radium", "canary", "vmp", "c2me", "moonrise");
		registerYield("SurfaceRuleBuilderMixin", "c2me", "noisium", "lithium", "radium", "canary", "vmp");
		registerYield("SurfaceRulesSequenceFastMixin", "c2me", "noisium", "lithium", "radium", "canary", "vmp");
		for (String m : new String[] {
			"DensityShiftAIdentityMixin", "DensityShiftBIdentityMixin", "DensityShiftIdentityMixin",
			"DensityHolderHolderIdentityMixin", "DensityMappedIdentityMixin",
			"DensityMarkerIdentityMixin", "DensityMulOrAddIdentityMixin", "DensityNoiseIdentityMixin",
			"DensityShiftedNoiseIdentityMixin",
			"DensityFindTopSurfaceIdentityMixin", "DensityIntervalSelectIdentityMixin",
			"DensitySplineIdentityMixin", "SplineCoordinateIdentityMixin",
			"FeaturePlacementFastMixin", "FeaturePlacerFastMixin", "PlacedFeatureFastMixin", "PlacementFilterShouldPlaceAccessor",
			"MaterialColumnFastMixin", "SurfaceColumnFastMixin", "BulkSectionAccessFastMixin",
			"HeightRangePlacementAccessor", "RandomOffsetPlacementAccessor", "RepeatingPlacementInvoker"
		}) {
			registerYield(m, "c2me", "noisium");
		}
		registerYield("SimpleBitStorageFastMixin", "lithium", "radium", "canary", "c2me");
		registerYield("LinearPaletteFastMixin", "lithium", "radium", "canary", "c2me");
		registerYield("PalettedContainerCopyInvoker", "lithium", "radium", "canary", "c2me", "noisium", "moonrise");
		registerYield("PalettedContainerFastMixin", "lithium", "radium", "canary", "c2me", "noisium", "moonrise");
		registerYield("PalettedContainerDataCowMixin", "lithium", "radium", "canary", "c2me", "noisium", "moonrise");
		registerYield("PackedLongArrayMixin", "lithium", "radium", "canary", "c2me", "noisium", "moonrise");
		registerYield("ChunkSectionSaveMixin", "lithium", "radium", "canary", "c2me", "noisium", "moonrise");
		registerYield("ChunkTaskPriorityQueueAccessor", "c2me", "moonrise", "vmp");
		registerYield("ChunkTicketBacklogMixin", "c2me", "moonrise", "vmp");
		registerYield("ChunkTicketThrottleMixin", "c2me", "moonrise", "vmp");
		for (String m : new String[] {"ChunkHolderLightMixin", "ChunkInhabitedTimeMixin", "ChunkLightFlagMixin", "ChunkResaveMixin", "ChunkTicksChangedMixin", "ChunkUpgradeMarkMixin",
				"LitChunkFlagMixin", "ServerLightUpdatesMixin", "SilentChunkChangesMixin", "StructureReferenceMixin"}) {
			registerYield(m, "c2me", "moonrise", "scalablelux", "starlight");
		}
		registerYield("AquiferFastMixin", "c2me", "noisium");
		registerYield("BlenderFastMixin", "c2me", "noisium");
		registerYield("BlendingDataFastMixin", "c2me", "noisium");
		registerYield("CubicSplineFastMixin", "c2me", "noisium");
		registerYield("DensityFunctionsAp2FastMixin", "c2me", "noisium");
		registerYield("GradientNoiseFastMixin", "c2me", "noisium");
		registerYield("ImprovedNoiseFastMixin", "c2me", "noisium");
		registerYield("MaterialRuleContextPoolMixin", "c2me", "noisium");
		registerYield("MaterialSystemFastMixin", "c2me", "noisium");
		registerYield("OreFeatureFastMixin", "c2me", "noisium");
		registerYield("OreVeinifierFastMixin", "c2me", "noisium");
		registerYield("SurfaceSystemFastMixin", "c2me", "noisium");
		registerYield("OreVeinRuleFastMixin", "c2me", "noisium");
		registerYield("PerlinNoiseFastMixin", "c2me", "noisium");
		registerYield("RandomStatePoolMixin", "c2me", "noisium");
		registerYield("SmearedPerlinNoiseFastMixin", "c2me", "noisium");
		registerYield("VerticalGradientFastMixin", "c2me", "noisium");
		registerYield("XoroshiroPositionalFastMixin", "c2me", "noisium");
		registerYield("BeardifierFastMixin", "c2me", "lithium", "radium", "canary");
		registerYield("NoiseChunkFastMixin", "c2me", "noisium");
		registerYield("NoiseSliceMixin", "c2me", "noisium");
		registerYield("NoiseInterpolatorAccess", "c2me", "noisium");
		registerYield("StateTestingPredicateFastMixin", "c2me", "noisium");
		registerYield("MonsterRoomFeatureFastMixin", "c2me", "noisium");
		registerYield("BiomeManagerFastMixin", "c2me", "lithium", "radium", "canary");
		registerYield("ClimateRTreeFastMixin", "c2me", "lithium", "radium", "canary");
		registerYield("ClimateRTreeNodeFastMixin", "c2me", "lithium", "radium", "canary");
		registerYield("UtilWorkerPriorityMixin", "c2me");
		registerYield("LightPacketOwnershipMixin", "replaymod", "flashback");
		registerYield("LightChunkCacheMixin", "scalablelux", "starlight", "lithium", "radium", "canary", "moonrise");
		registerYield("LightSectionCacheMixin", "scalablelux", "starlight", "lithium", "radium", "canary", "moonrise");
		registerYield("LayerLightSectionStorageFastMixin", "scalablelux", "starlight", "lithium", "radium", "canary", "moonrise");
		registerYield("BlockLightMapCopyMixin", "scalablelux", "starlight", "lithium", "radium", "canary", "moonrise");
		registerYield("SkyLightMapCopyMixin", "scalablelux", "starlight", "lithium", "radium", "canary", "moonrise");
		registerYield("ChunkSkyLightSourcesMixin", "scalablelux", "starlight", "lithium", "radium", "canary", "moonrise");
		registerYield("LightWorkMixin", "scalablelux", "starlight", "lithium", "radium", "canary", "moonrise");
		registerYield("ConnectionFlushMixin", "krypton");
		registerYield("VarIntFastMixin", "krypton");
		registerYield("Utf8StringFastMixin", "krypton");
		registerYield("VarLongFastMixin", "krypton");
		registerYield("ProfilerFastMixin", "badoptimizations");
	}

	@Override
	public String getRefMapperConfig() {
		return null;
	}

	@Override
	public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
		String simple = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
		if (disabledViaProp.contains(simple) || disabledViaProp.contains("ALL")) {
			MixinHealth.recordStoodDown(simple, "ephemera.mixin.disable");
			return false;
		}
		if ("GizmosTemporaryCollectionMixin".equals(simple) && disabledViaProp.contains("GizmosCollectorAccess")) {
			MixinHealth.recordStoodDown(simple, "GizmosCollectorAccess disabled");
			return false;
		}
		if ("GizmosPoolMixin".equals(simple)
			&& (disabledViaProp.contains("GizmosTemporaryCollectionMixin") || disabledViaProp.contains("GizmosCollectorAccess"))) {
			MixinHealth.recordStoodDown(simple, "GizmosTemporaryCollectionMixin disabled");
			return false;
		}
		if ("PalettedContainerFastMixin".equals(simple) && disabledViaProp.contains("PalettedContainerCopyInvoker")) {
			MixinHealth.recordStoodDown(simple, "PalettedContainerCopyInvoker disabled");
			return false;
		}
		if ("EntityCustomNameCacheMixin".equals(simple) && disabledViaProp.contains("SynchedEntityDataCustomNameMixin")) {
			MixinHealth.recordStoodDown(simple, "SynchedEntityDataCustomNameMixin disabled");
			return false;
		}
		if ("SynchedEntityDataCustomNameMixin".equals(simple) && disabledViaProp.contains("EntityCustomNameCacheMixin")) {
			MixinHealth.recordStoodDown(simple, "EntityCustomNameCacheMixin disabled");
			return false;
		}
		if ("NoiseChunkFastMixin".equals(simple) && disabledViaProp.contains("NoiseInterpolatorAccess")) {
			MixinHealth.recordStoodDown(simple, "NoiseInterpolatorAccess disabled");
			return false;
		}
		if ("BlenderFastMixin".equals(simple) && disabledViaProp.contains("BlendingDataFastMixin")) {
			MixinHealth.recordStoodDown(simple, "BlendingDataFastMixin disabled");
			return false;
		}
		if ("EntityFluidInteractionFastMixin".equals(simple) && disabledViaProp.contains("EntityFluidTrackerMixin")) {
			MixinHealth.recordStoodDown(simple, "EntityFluidTrackerMixin disabled");
			return false;
		}
		if (MC_26_2_ONLY.contains(simple) && !IS_MC_26_2) {
			MixinHealth.recordStoodDown(simple, "mc!=26.2");
			return false;
		}
		EphemeraConfig cfg = EphemeraCommon.config();
		if (!isConfigEnabled(simple, cfg)) {
			MixinHealth.recordStoodDown(simple, "config");
			return false;
		}
		String requiredMod = requiresRules.get(simple);
		if (requiredMod != null && !FabricLoader.getInstance().isModLoaded(requiredMod)) {
			MixinHealth.recordStoodDown(simple, "requires:" + requiredMod);
			return false;
		}
		if (cfg.modStandDownEnabled) {
			List<String> owners = yieldRules.get(simple);
			if (owners != null) {
				FabricLoader loader = FabricLoader.getInstance();
				for (String modId : owners) {
					if (loader.isModLoaded(modId)) {
						MixinHealth.recordStoodDown(simple, modId);
						return false;
					}
				}
			}
		}
		MixinHealth.recordEligible(simple);
		return true;
	}

	@Override
	public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

	@Override
	public List<String> getMixins() {
		return null;
	}

	@Override
	public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

	@Override
	public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
		if (mixinClassName != null) {
			String simple = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
			MixinHealth.recordApplied(simple);
		}
	}
}
