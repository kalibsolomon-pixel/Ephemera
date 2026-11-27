package com.ephemera.mixin.client.fastwrite;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.fastwrite.FastCuboidWriter;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Establishes a reentrant, exception-safe render-thread validation scope around
 * {@link Model#renderToBuffer} inside {@link ModelFeatureRenderer#prepareModel} for pure vanilla
 * {@code net.minecraft.client.model.*} models so {@link FastCuboidWriter} validates each shared
 * {@code ModelPart.Cube} once per frame rather than repeating 54-field mutation checks across every
 * mob/chest instance of the same model.
 */
@Mixin(ModelFeatureRenderer.class)
abstract class ModelFeatureRendererScopeMixin {
	@Unique private static volatile int ephemera$baseModelClean = -1;
	@Unique private static Class<?> ephemera$lastModelCls0;
	@Unique private static Class<?> ephemera$lastModelCls1;
	@Unique private static boolean ephemera$lastModelVanilla0;
	@Unique private static boolean ephemera$lastModelVanilla1;
	@Unique
	private static final ClassValue<Boolean> EPHEMERA$VANILLA_MODEL = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			if (!type.getName().startsWith("net.minecraft.client.model.")) {
				return false;
			}
			for (Class<?> c = type; c != null && c != Model.class; c = c.getSuperclass()) {
				if (ClientMixinIntrospection.hasForeignMixins(c)) {
					return false;
				}
			}
			return true;
		}
	};

	@Unique
	private static boolean ephemera$isVanillaModelRenderThread(Model<?> model) {
		int base = ephemera$baseModelClean;
		if (base < 0) {
			boolean clean = !ClientMixinIntrospection.hasForeignMixins(Model.class)
				&& !ClientMixinIntrospection.hasForeignMixins(ModelPart.class)
				&& !ClientMixinIntrospection.hasForeignMixins(ModelPart.Cube.class);
			base = clean ? 1 : 0;
			ephemera$baseModelClean = base;
		}
		if (base == 0 || model == null) {
			return false;
		}
		Class<?> cls = model.getClass();
		if (cls == ephemera$lastModelCls0) {
			return ephemera$lastModelVanilla0;
		}
		if (cls == ephemera$lastModelCls1) {
			return ephemera$lastModelVanilla1;
		}
		boolean ok = EPHEMERA$VANILLA_MODEL.get(cls);
		ephemera$lastModelCls1 = ephemera$lastModelCls0;
		ephemera$lastModelVanilla1 = ephemera$lastModelVanilla0;
		ephemera$lastModelCls0 = cls;
		ephemera$lastModelVanilla0 = ok;
		return ok;
	}

	@WrapOperation(
		method = "prepareModel",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/model/Model;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V"
		)
	)
	private void ephemera$scopeVanillaModelValidation(
		Model<?> model,
		PoseStack poseStack,
		VertexConsumer consumer,
		int packedLight,
		int packedOverlay,
		int color,
		Operation<Void> original
	) {
		if (!FastCuboidWriter.isOnRenderThread()) {
			original.call(model, poseStack, consumer, packedLight, packedOverlay, color);
			return;
		}
		long prev = ephemera$isVanillaModelRenderThread(model)
			? FastCuboidWriter.enterVanillaModelScope()
			: FastCuboidWriter.clearVanillaModelScope();
		try {
			original.call(model, poseStack, consumer, packedLight, packedOverlay, color);
		} finally {
			FastCuboidWriter.exitVanillaModelScope(prev);
		}
	}
}
