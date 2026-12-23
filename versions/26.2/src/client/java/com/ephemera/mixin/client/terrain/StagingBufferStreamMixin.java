package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.VertexStream;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.GlBuffer;
import com.mojang.blaze3d.systems.CommandEncoder;
import java.nio.ByteBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Sends chunk uploads through {@link VertexStream} on OpenGL drivers that would stop the frame for them. */
@Mixin(targets = "com.mojang.blaze3d.vertex.StagingBuffer$Cpu")
abstract class StagingBufferStreamMixin {
	@WrapOperation(method = "copyTo", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/systems/CommandEncoder;writeToBuffer(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Ljava/nio/ByteBuffer;)V"))
	private void ephemera$stream(CommandEncoder encoder, GpuBufferSlice target, ByteBuffer data, Operation<Void> original) {
		if (!(target.buffer() instanceof GlBuffer buffer) || !VertexStream.write(buffer.handle(), target.offset(), data)) {
			original.call(encoder, target, data);
		}
	}
}
