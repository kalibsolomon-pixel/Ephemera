package com.ephemera.mixin;

import java.lang.reflect.Method;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/**
 * Runtime introspection helper for detecting foreign (non-Ephemera) mixins merged onto a target
 * class before enabling bypass fast paths (e.g. direct particle emission or direct ModelPart
 * Euler rotation). Fails closed if inspection throws.
 */
public final class ClientMixinIntrospection {
	private ClientMixinIntrospection() {}

	public static boolean hasForeignMixins(Class<?> target) {
		if (target == null) {
			return true;
		}
		try {
			String targetName = target.getName();
			for (Method m : target.getDeclaredMethods()) {
				MixinMerged merged = m.getAnnotation(MixinMerged.class);
				if (merged != null) {
					String mixinName = merged.mixin();
					if (mixinName == null) {
						return true;
					}
					if (!mixinName.startsWith("com.ephemera.")
							&& !isAllowedFabricMixinMethod(targetName, mixinName, m.getName())) {
						return true;
					}
				}
			}
			return false;
		} catch (Throwable t) {
			return true;
		}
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
		return false;
	}
}
