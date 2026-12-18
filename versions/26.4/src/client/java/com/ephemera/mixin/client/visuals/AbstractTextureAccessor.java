package com.ephemera.mixin.client.visuals;

import com.mojang.renderpearl.api.textures.GpuSampler;
import net.minecraft.client.renderer.texture.TextureResources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;

@Mixin(TextureResources.class)
public abstract class AbstractTextureAccessor implements com.ephemera.visuals.AtlasSamplerAccess {
	@Unique private GpuSampler ephemera$override;

	public void ephemera$setSampler(GpuSampler sampler) {
		ephemera$override = sampler;
	}

	@ModifyReturnValue(method = "sampler", at = @At("RETURN"))
	private GpuSampler ephemera$overrideSampler(GpuSampler original) {
		return ephemera$override == null ? original : ephemera$override;
	}
}
