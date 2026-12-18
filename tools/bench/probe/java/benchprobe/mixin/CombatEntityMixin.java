package benchprobe.mixin;

import benchprobe.BenchProbeClient;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityRenderer.class)
abstract class CombatEntityMixin {
	@Inject(method = "extractRenderState", at = @At("RETURN"))
	private void ephemeraBench$observe(Entity entity, EntityRenderState state, float partialTick, CallbackInfo ci) {
		BenchProbeClient.observeTarget(entity, state);
	}
}
