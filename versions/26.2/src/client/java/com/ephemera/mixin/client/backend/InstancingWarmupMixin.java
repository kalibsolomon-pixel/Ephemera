package com.ephemera.mixin.client.backend;

import com.ephemera.render.instancing.InstancedGpu;
import com.ephemera.engine.common.EntityClassIndex;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Both the model and shader reload listeners have completed here, including on pack changes. */
@Mixin(Minecraft.class)
abstract class InstancingWarmupMixin {
	@Inject(method = "onResourceLoadFinished", at = @At("HEAD"), require = 0)
	private void ephemera$warmInstancing(CallbackInfo ci) {
		// ClientLevel.addEntity otherwise resolves these method hierarchies on first spawn.
		// Do this after resource loading on the client thread, without constructing entities.
		if (com.ephemera.EphemeraCommon.config().engineFastChunkLookup) {
			try {
				EntityClassIndex.canCollideOverride(RemotePlayer.class);
				EntityClassIndex.canCollideOverride(ItemEntity.class);
				EntityClassIndex.canCollideOverride(ArmorStand.class);
			} catch (LinkageError | SecurityException unavailable) {
				// Optional mod types may be unavailable during reload. Leave resolution to first use.
			}
		}
		InstancedGpu.warmOpenGlPipelines();
	}
}
