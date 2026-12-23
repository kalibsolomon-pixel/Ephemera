package com.ephemera.render.terrain;

import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

final class TerrainAccess {
	private TerrainAccess() {}

	static Vec3 camera() {
		return Minecraft.getInstance().gameRenderer.getMainCamera().position();
	}

	static BlockPos cameraBlock() {
		return Minecraft.getInstance().gameRenderer.getMainCamera().blockPosition();
	}

	static void bindTextures(RenderPass pass, GpuTextureView atlas, GpuSampler sampler) {
		pass.bindTexture("Sampler0", atlas, sampler);
		pass.bindTexture("Sampler2", Minecraft.getInstance().gameRenderer.lightTexture().getTextureView(),
			RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
	}
}
