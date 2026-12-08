package com.ephemera.render.terrain;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.DynamicUniformStorage;

public interface CountedUniformStorage {
	GpuBufferSlice[] ephemera$writeUniforms(DynamicUniformStorage.DynamicUniform[] uniforms, int count);
}
