package com.ephemera.mixin;

import com.ephemera.engine.common.GameNames;
import java.lang.reflect.Method;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/**
 * Runtime introspection helper for detecting foreign (non-Ephemera) mixins merged onto a target
 * class before enabling bypass fast paths (e.g. direct particle emission or direct ModelPart
 * Euler rotation). Fails closed if inspection throws.
 */
public final class ClientMixinIntrospection {
	private ClientMixinIntrospection() {}

	/**
	 * Returns {@code true} if {@code target} carries any foreign merged mixin method other than
	 * read-only {@link Accessor} getters and verified harmless Fabric API hooks. Conservative for
	 * stateful caches/pools where an external {@code @Accessor} setter or {@code @Invoker} could
	 * mutate internal fields behind the cache's back.
	 */
	public static boolean hasForeignMixins(Class<?> target) {
		return target == null || (POLICIES.get(target) & FOREIGN_STATE) != 0;
	}

	/**
	 * Returns {@code true} if {@code target} carries any foreign merged mixin method that can hook,
	 * redirect, wrap, or overwrite target class behavior. Pure {@link Accessor} (getter or setter)
	 * and {@link Invoker} proxies never intercept vanilla method execution, so bypasses that read
	 * live object fields on every frame (such as {@code ParticleCullingManager}) stay active even
	 * when another mod (e.g. Aurora Client's {@code ParticleAccessor}) adds accessor interfaces.
	 */
	public static boolean hasForeignMethodHooks(Class<?> target) {
		return target == null || (POLICIES.get(target) & FOREIGN_HOOKS) != 0;
	}

	/** CPU geometry validation reads live poses. GPU pose capture retains the stricter hook policy. */
	public static boolean hasForeignModelGeometryHooks(Class<?> target) {
		return target == null || (POLICIES.get(target) & FOREIGN_GEOMETRY) != 0;
	}

	/** For block models, which Fabric's own renderer always extends: only other mods' hooks count. */
	public static boolean hasHooksBesidesFabric(Class<?> target) {
		try {
			for (Method method : target.getDeclaredMethods()) {
				MixinMerged merged = method.getAnnotation(MixinMerged.class);
				if (merged != null && !merged.mixin().startsWith("com.ephemera.")
						&& !merged.mixin().startsWith("net.fabricmc.fabric.") && !isAllowedAccessorMethod(method, true)) {
					return true;
				}
			}
			return false;
		} catch (Throwable failure) {
			return true;
		}
	}

	/**
	 * For {@code NameTagDisplayCache}'s entity-hierarchy guard: ignores Ephemera, Fabric API,
	 * accessors/invokers, and verified Aurora Client entity hooks that never touch display name,
	 * scoreboard name, custom name, type name, or team resolution. Fails closed on any other hook.
	 */
	public static boolean hasNonNameTagEntityHooks(Class<?> target) {
		if (target == null) {
			return true;
		}
		try {
			String name = GameNames.readableClass(target.getName());
			for (Method method : target.getDeclaredMethods()) {
				MixinMerged merged = method.getAnnotation(MixinMerged.class);
				if (merged == null) {
					continue;
				}
				String mixin = merged.mixin();
				if (mixin == null) {
					return true;
				}
				if (mixin.startsWith("com.ephemera.")
						|| mixin.startsWith("net.fabricmc.fabric.")
						|| isAllowedAccessorMethod(method, true)
						|| isAllowedAuroraEntityNameHook(name, mixin, method.getName())) {
					continue;
				}
				return true;
			}
			return false;
		} catch (Throwable failure) {
			return true;
		}
	}

	private static final int FOREIGN_STATE = 1;
	private static final int FOREIGN_HOOKS = 2;
	private static final int FOREIGN_GEOMETRY = 4;
	private static final int ALL = FOREIGN_STATE | FOREIGN_HOOKS | FOREIGN_GEOMETRY;

	private static final ClassValue<Integer> POLICIES = new ClassValue<>() {
		@Override
		protected Integer computeValue(Class<?> target) {
			int flags = 0;
			try {
				String name = GameNames.readableClass(target.getName());
				for (Method method : target.getDeclaredMethods()) {
					MixinMerged merged = method.getAnnotation(MixinMerged.class);
					if (merged == null) continue;
					String mixin = merged.mixin();
					if (mixin == null) return ALL;
					String hook = method.getName();
					if (mixin.startsWith("com.ephemera.") || isAllowedAccessorMethod(method, false)
							|| isAllowedFabricMixinMethod(name, mixin, hook)
							|| isAllowedAuroraMixinMethod(name, mixin, hook)) continue;
					flags |= FOREIGN_STATE;
					if (isAllowedAccessorMethod(method, true)) continue;
					flags |= FOREIGN_HOOKS;
					if (!isPoseOnly(name, mixin, hook)) return ALL;
				}
				return flags;
			} catch (Throwable failure) {
				return ALL;
			}
		}
	};

	private static boolean isPoseOnly(String target, String mixin, String method) {
		if (!"net.minecraft.client.model.HumanoidModel".equals(target)
				|| !"com.aurora.client.mixin.ThirdPersonPoseMixin".equals(mixin)) return false;
		if (method.startsWith("handler$")) {
			int suffix = method.lastIndexOf("$aurora$");
			if (suffix < 0) return false;
			method = method.substring(suffix + 1);
		}
		return switch (method) {
			case "aurora$pose", "aurora$applyAction", "aurora$row", "aurora$arm" -> true;
			default -> false;
		};
	}

	static boolean isAllowedAccessorMethod(Method m, boolean allowMutatingAndInvokers) {
		if (m.isAnnotationPresent(Accessor.class)) {
			if (allowMutatingAndInvokers) {
				return true;
			}
			// Read-only getter: 0 parameters and non-void return value.
			return m.getParameterCount() == 0 && m.getReturnType() != void.class;
		}
		return allowMutatingAndInvokers && m.isAnnotationPresent(Invoker.class);
	}

	/**
	 * Strictly target- and method-scoped allowlist for verified harmless Fabric API mixins so that
	 * standard Fabric launches do not disable Ephemera's direct model/texture fast paths, while
	 * still failing closed if Fabric adds any new hook method to these classes in a future release.
	 */
	static boolean isAllowedFabricMixinMethod(String targetName, String mixinName, String methodName) {
		if ("net.minecraft.client.renderer.block.FluidRenderer".equals(targetName)
				&& "net.fabricmc.fabric.mixin.client.rendering.fluid.FluidRendererMixin".equals(mixinName)) {
			// Handler dispatch and overlay selection leave corner heights untouched.
			return methodName.endsWith("$onHeadRender") || methodName.endsWith("$modifyNonOverlayCheck");
		}
		if ("net.minecraft.client.renderer.entity.LivingEntityRenderer".equals(targetName)) {
			// Fabric 25.3.3 exposes addLayer and checks head equipment during state extraction.
			// Neither hook runs during setupRotations or receives its quaternion.
			if ("net.fabricmc.fabric.mixin.client.rendering.LivingEntityRendererAccessor".equals(mixinName)) {
				return "callAddLayer".equals(methodName);
			}
			if ("net.fabricmc.fabric.mixin.client.rendering.LivingEntityRendererMixin".equals(mixinName)) {
				return methodName.startsWith("wrapOperation$")
					&& (methodName.endsWith("$toggleDefaultHeadItem")
						|| methodName.contains("$toggleDefaultHeadItem$mixinextras$bridge$"));
			}
		}
		if ("net.minecraft.client.model.Model".equals(targetName)
				&& "net.fabricmc.fabric.mixin.client.rendering.ModelMixin".equals(mixinName)) {
			// ModelMixin (fabric-rendering-v1) only populates childPartMap at <init> TAIL and
			// adds getChildPart/copyTransforms helpers; never hooks renderToBuffer or Cube.polygons.
			return "getChildPart".equals(methodName)
				|| "copyTransforms".equals(methodName)
				|| methodName.endsWith("$copyTransforms")
				|| "fabric$calculateChildParts".equals(methodName)
				|| "fillChildPartMap".equals(methodName)
				|| methodName.endsWith("$fillChildPartMap")
				|| methodName.contains("lambda$copyTransforms$");
		}
		if ("net.minecraft.client.model.geom.ModelPart".equals(targetName)
				&& "net.fabricmc.fabric.mixin.client.rendering.ModelPartAccessor".equals(mixinName)) {
			// ModelPartAccessor (fabric-rendering-v1) only declares @Invoker("addAllChildren").
			return "fabric$callAddAllChildren".equals(methodName);
		}
		if ("net.minecraft.client.renderer.texture.TextureManager".equals(targetName)
				&& "net.fabricmc.fabric.mixin.resource.client.KeyedClientResourceReloadListenerMixin".equals(mixinName)) {
			// KeyedClientResourceReloadListenerMixin (fabric-resource-loader-v1) only adds fabric$getId().
			return "fabric$getId".equals(methodName);
		}
		if ("net.minecraft.client.gui.GuiGraphicsExtractor".equals(targetName)
				&& "net.fabricmc.fabric.mixin.client.rendering.GuiGraphicsExtractorMixin".equals(mixinName)) {
			// GuiGraphicsExtractorMixin (fabric-rendering-v1, MC 26.2 and 26.3) only injects
			// drawStackOverlay at itemDecorations RETURN to fire ExtractItemDecorationsCallback;
			// it never touches <init>, pose or the Matrix3x2fStack.
			return "drawStackOverlay".equals(methodName) || methodName.endsWith("$drawStackOverlay");
		}
		if ("net.minecraft.client.renderer.StagedVertexBuffer$Draw".equals(targetName)
				&& "net.fabricmc.fabric.mixin.client.rendering.StagedVertexBufferDrawAccessor".equals(mixinName)) {
			// StagedVertexBufferDrawAccessor (fabric-rendering-v1) only declares @Accessor("indexCount").
			return "fabric$indexCount".equals(methodName);
		}
		if ("net.minecraft.client.renderer.chunk.RenderSectionRegion".equals(targetName)
				&& ("net.fabricmc.fabric.mixin.blockgetter.client.RenderSectionRegionMixin".equals(mixinName)
					|| "net.fabricmc.fabric.mixin.blockview.client.RenderSectionRegionMixin".equals(mixinName))) {
			// RenderSectionRegionMixin (fabric-block-getter-api-v2 / legacy fabric-block-view-api-v2)
			// only implements FabricBlockView render-data and biome helpers; it never hooks
			// getBlockState, getFluidState, getLightEngine, or retains BlockPos arguments.
			return "getBlockEntityRenderData".equals(methodName)
				|| "fabric_acceptRenderDataMap".equals(methodName)
				|| "hasBiomes".equals(methodName)
				|| "getBiomeFabric".equals(methodName);
		}
		if ("net.minecraft.client.particle.TerrainParticle".equals(targetName)) {
			// Both Fabric API TerrainParticle mixins only hook construction (tint filtering,
			// particle factory redirect, and particle icon lookup); neither touches extract,
			// getLayer, getLightCoords, getQuadSize, or UV getters.
			if ("net.fabricmc.fabric.mixin.client.particle.TerrainParticleMixin".equals(mixinName)) {
				return (methodName.startsWith("wrapOperation$")
						&& (methodName.endsWith("$removeUntintableParticles")
							|| methodName.contains("$removeUntintableParticles$mixinextras$bridge$")))
					|| (methodName.startsWith("redirect$")
						&& (methodName.endsWith("$constructTerrainParticle")
							|| methodName.contains("$constructTerrainParticle$mixinextras$bridge$")));
			}
			if ("net.fabricmc.fabric.mixin.client.renderer.block.particle.TerrainParticleMixin".equals(mixinName)) {
				return methodName.startsWith("redirect$")
					&& (methodName.endsWith("$getParticleIconProxy")
						|| methodName.contains("$getParticleIconProxy$mixinextras$bridge$"));
			}
		}
		return false;
	}

	private static boolean matchesAuroraHook(String methodName, String hookName) {
		return hookName.equals(methodName)
			|| methodName.endsWith("$" + hookName)
			|| methodName.contains("$" + hookName + "$mixinextras$bridge$");
	}

	/**
	 * Strictly target- and method-scoped allowlist for verified orthogonal Aurora Client mixins so
	 * Ephemera's zero-alloc entity light probe, LivingEntity yaw quaternion reuse, TextureManager
	 * MRU cache, dry-weather rain-fog skip, GUI retained atlas skip, GPU item instancing, and
	 * equipment layer key cache stay active alongside Aurora while failing closed on any new hook.
	 */
	static boolean isAllowedAuroraMixinMethod(String targetName, String mixinName, String methodName) {
		if ("net.minecraft.client.renderer.entity.EntityRenderer".equals(targetName)
				&& "com.aurora.client.mixin.memory.MemoryEntityVisibilityMixin".equals(mixinName)) {
			// Only hooks shouldRender(); never touches getPackedLightCoords / getBlockLightLevel / getSkyLightLevel.
			return matchesAuroraHook(methodName, "aurora$memory$hidden");
		}
		if ("net.minecraft.client.renderer.texture.TextureManager".equals(targetName)
				&& "com.aurora.client.mixin.TextureManagerAnimationMixin".equals(mixinName)) {
			// Only hooks tick() to count animation steps; never touches getTexture / register / release / close.
			return matchesAuroraHook(methodName, "aurora$countAnimationStep");
		}
		if ("net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment".equals(targetName)) {
			// Both hooks only inject at setupFog TAIL and never touch rainFogMultiplier / updateRainFogState.
			if ("com.aurora.client.mixin.NoFogMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "aurora$multiplyFog");
			}
			if ("com.aurora.client.mixin.memory.MemoryFogMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "aurora$memory$fog");
			}
		}
		if ("net.minecraft.client.renderer.feature.ItemFeatureRenderer".equals(targetName)
				&& "com.aurora.client.mixin.ItemFeatureRendererFlatFacesMixin".equals(mixinName)) {
			// Only skips edge-on quads while GuiFlatFaces is active inside GuiItemAtlas.drawToSlot;
			// world/hand/entity item submits always run with GuiFlatFaces inactive.
			return matchesAuroraHook(methodName, "aurora$skipEdgeOn");
		}
		if ("net.minecraft.client.gui.render.GuiItemAtlas".equals(targetName)
				&& "com.aurora.client.mixin.GuiItemAtlasFlatFacesMixin".equals(mixinName)) {
			// Only sets/clears GuiFlatFaces thread state around drawToSlot; never mutates atlas slots/textures.
			return matchesAuroraHook(methodName, "aurora$scopeFlatFaces");
		}
		if ("net.minecraft.client.renderer.entity.layers.EquipmentLayerRenderer".equals(targetName)
				&& "com.aurora.client.mixin.EquipmentLayerRendererMixin".equals(mixinName)) {
			// Only adjusts armor/trim RenderType and hurt overlay arg for Hit Color; never touches
			// LayerTextureKey construction or layerTextureLookup.
			return matchesAuroraHook(methodName, "aurora$swapArmorRenderType")
				|| matchesAuroraHook(methodName, "aurora$applyHurtOverlay")
				|| matchesAuroraHook(methodName, "aurora$swapTrimRenderType")
				|| matchesAuroraHook(methodName, "aurora$applyTrimHurtOverlay");
		}
		if ("net.minecraft.client.gui.GuiGraphicsExtractor".equals(targetName)
				&& "com.aurora.client.mixin.MenuMouseMixin".equals(mixinName)) {
			// Only scales mouseX()/mouseY() return values on 26.4+; never touches pose/Matrix3x2fStack.
			return matchesAuroraHook(methodName, "aurora$menuCoordinate");
		}
		if ("net.minecraft.client.renderer.entity.player.AvatarRenderer".equals(targetName)) {
			// Name decoration, motion sampling and the classic sneak offset fill in or read a render
			// state while it is extracted or drawn. None keeps it, and none touches light.
			String hook = methodName.startsWith("handler$") ? methodName.substring(Math.max(0, methodName.indexOf("aurora$"))) : methodName;
			return switch (mixinName) {
				case "com.aurora.client.mixin.PlayerEntityRendererMixin" ->
					"aurora$decorateNameTag".equals(hook) || "aurora$decorate".equals(hook) || "aurora$pingComponent".equals(hook);
				case "com.aurora.client.mixin.AvatarMotionMixin" -> "aurora$extractMotion".equals(hook);
				case "com.aurora.client.mixin.ClassicSneakPoseMixin" -> "aurora$classicSneak".equals(hook);
				default -> false;
			};
		}
		if ("net.minecraft.client.renderer.entity.LivingEntityRenderer".equals(targetName)) {
			// None of these hooks run during setupRotations() or retain its yaw Quaternionf.
			if ("com.aurora.client.mixin.HitColorFlashLengthMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "aurora$flashLength");
			}
			if ("com.aurora.client.mixin.LivingEntityRendererExtractMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "aurora$captureHealth");
			}
			if ("com.aurora.client.mixin.LivingEntityRendererNameTagMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "aurora$allowSelfNameTagInThirdPerson");
			}
			if ("com.aurora.client.mixin.PlayerHealthLabelMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "aurora$drawHealth")
					|| matchesAuroraHook(methodName, "aurora$hpLabel")
					|| matchesAuroraHook(methodName, "healthColor")
					|| matchesAuroraHook(methodName, "formatHp");
			}
			if ("com.aurora.client.mixin.memory.MemoryNametagMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "aurora$memory$nametag");
			}
		}
		return false;
	}

	/**
	 * Strictly scoped allowlist for verified Aurora Client entity mixins that never hook
	 * {@code getDisplayName}, {@code getName}, {@code getTeam}, {@code getScoreboardName},
	 * {@code getCustomName}, or {@code getTypeName}. Used only by {@link #hasNonNameTagEntityHooks}.
	 */
	static boolean isAllowedAuroraEntityNameHook(String targetName, String mixinName, String methodName) {
		if ("net.minecraft.world.entity.Entity".equals(targetName)
				&& "com.aurora.client.mixin.EntityMixin".equals(mixinName)) {
			// Only hooks turn(DD)V for Free Look.
			return matchesAuroraHook(methodName, "aurora$divertMouseToFreeLook");
		}
		if ("net.minecraft.world.entity.LivingEntity".equals(targetName)) {
			if ("com.aurora.client.mixin.RetroBodyTurnMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "aurora$retroBodyTarget")
					|| matchesAuroraHook(methodName, "aurora$retroHeadLimit")
					|| matchesAuroraHook(methodName, "aurora$retro");
			}
			if ("com.aurora.client.mixin.hitreg.DamageMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "handleDamageEvent");
			}
			if ("com.aurora.client.mixin.pulsar.LivingEntityMixin".equals(mixinName)) {
				return matchesAuroraHook(methodName, "aurora$pulsar$jump");
			}
		}
		if ("net.minecraft.client.player.AbstractClientPlayer".equals(targetName)
				&& "com.aurora.client.mixin.StreamerSkinMixin".equals(mixinName)) {
			return matchesAuroraHook(methodName, "aurora$hideOwnSkin");
		}
		if ("net.minecraft.client.player.RemotePlayer".equals(targetName)
				&& "com.aurora.client.mixin.RemoteItemUseMixin".equals(mixinName)) {
			return matchesAuroraHook(methodName, "aurora$countUse")
				|| "getTicksUsingItem".equals(methodName);
		}
		if ("net.minecraft.client.player.LocalPlayer".equals(targetName)
				&& "com.aurora.client.mixin.hitreg.PlayerMixin".equals(mixinName)) {
			return matchesAuroraHook(methodName, "crit")
				|| matchesAuroraHook(methodName, "magicCrit");
		}
		return false;
	}
}
