package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.StagedVertexBufferRetainAccess;
import com.mojang.blaze3d.systems.GpuDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(targets = "net.minecraft.client.renderer.StagedVertexBuffer$GpuBufferPool")
public interface StagedVertexBufferPoolEndFrameMixin extends StagedVertexBufferRetainAccess.PoolEndFrame {
	@Override
	@Invoker("endFrame")
	void ephemera$endFrame(GpuDevice device);
}
