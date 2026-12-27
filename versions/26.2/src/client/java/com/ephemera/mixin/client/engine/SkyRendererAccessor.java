package com.ephemera.mixin.client.engine;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SkyRenderer.class)
public interface SkyRendererAccessor {
	@Accessor("renderTarget") RenderTarget ephemera$renderTarget();
	@Accessor("celestialsAtlas") TextureAtlas ephemera$celestialsAtlas();
	@Accessor("topSkyBuffer") GpuBuffer ephemera$topSkyBuffer();
	@Accessor("bottomSkyBuffer") GpuBuffer ephemera$bottomSkyBuffer();
	@Accessor("sunBuffer") GpuBuffer ephemera$sunBuffer();
	@Accessor("moonBuffer") GpuBuffer ephemera$moonBuffer();
	@Accessor("sunriseBuffer") GpuBuffer ephemera$sunriseBuffer();
	@Accessor("starBuffer") GpuBuffer ephemera$starBuffer();
	@Accessor("quadIndices") RenderSystem.AutoStorageIndexBuffer ephemera$quadIndices();
	@Accessor("starIndexCount") int ephemera$starIndexCount();
}
