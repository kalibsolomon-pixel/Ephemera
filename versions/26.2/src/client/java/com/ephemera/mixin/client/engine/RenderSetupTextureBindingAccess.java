package com.ephemera.mixin.client.engine;

import com.mojang.blaze3d.textures.GpuSampler;
import java.util.function.Supplier;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.client.renderer.rendertype.RenderSetup$TextureBinding")
public interface RenderSetupTextureBindingAccess {
	@Accessor("location")
	Identifier ephemera$location();

	@Accessor("sampler")
	Supplier<GpuSampler> ephemera$sampler();
}
