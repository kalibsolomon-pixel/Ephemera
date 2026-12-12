package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.ReusableListIterators;
import java.util.Iterator;
import java.util.List;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates per-entity {@code ArrayList$Itr} allocations inside {@link LivingEntityRenderer#submit}
 * when iterating {@code this.layers} (~38 MB / 8 s in entity-dense scenes).
 */
@Mixin(LivingEntityRenderer.class)
abstract class LivingEntityRendererLayersFastMixin {
	@Redirect(
		method = "submit(Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
		at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;")
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static Iterator ephemera$reuseLayersIterator(List layers) {
		return ReusableListIterators.acquire(layers);
	}
}
