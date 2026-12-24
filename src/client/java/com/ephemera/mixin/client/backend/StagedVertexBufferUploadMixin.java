package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.ByteBufferBuilderResultAccess;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Replaces the per-slice {@code slice.byteBuffer()} + {@code ByteBuffer.put(ByteBuffer)} copy
 * loop inside {@link StagedVertexBuffer#uploadDrawsToBuffers} with a single direct
 * {@link MemoryUtil#memCopy} loop using validated native addresses, eliminating per-slice
 * {@code DirectByteBuffer} and {@code ArrayList$Itr} allocations on both MC 26.2 and MC 26.3.
 */
@Mixin(StagedVertexBuffer.class)
abstract class StagedVertexBufferUploadMixin {
	@ModifyExpressionValue(
		method = "uploadDrawsToBuffers",
		at = @At(
			value = "FIELD",
			target = "Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;vertexBufferSlices:Ljava/util/List;",
			opcode = 180 /* GETFIELD */
		),
		require = 1
	)
	private List<ByteBufferBuilder.Result> ephemera$directCopySlices(
		List<ByteBufferBuilder.Result> slices,
		@Local ByteBuffer mappedData
	) {
		int count = slices.size();
		if (count == 0 || !mappedData.isDirect() || mappedData.isReadOnly() || !RenderSystem.isOnRenderThread()) {
			return slices;
		}
		if (count == 1) {
			ByteBufferBuilder.Result slice = slices.get(0);
			if (slice == null || slice.getClass() != ByteBufferBuilder.Result.class
					|| !(slice instanceof ByteBufferBuilderResultAccess access)) {
				return slices;
			}
			int len = slice.size();
			if (len < 0) {
				return slices;
			}
			long dstBase = MemoryUtil.memAddress0(mappedData);
			if (dstBase == 0L) {
				return slices;
			}
			int dstPos = mappedData.position();
			int dstLim = mappedData.limit();
			if (len > dstLim - dstPos) {
				throw new BufferOverflowException();
			}
			if (len > 0) {
				long srcAddr = access.ephemera$validatedAddress();
				long dstAddr = dstBase + dstPos;
				if (srcAddr + len <= dstAddr || dstAddr + len <= srcAddr) {
					MemoryUtil.memCopy(srcAddr, dstAddr, len);
					mappedData.position(dstPos + len);
				} else {
					mappedData.put(slice.byteBuffer());
				}
			}
			return Collections.emptyList();
		}
		long dstBase = MemoryUtil.memAddress0(mappedData);
		if (dstBase == 0L) {
			return slices;
		}
		int startDstPos = mappedData.position();
		int dstPos = startDstPos;
		int dstLim = mappedData.limit();
		long runSrc = 0L;
		long runDst = 0L;
		int runLen = 0;
		try {
			for (int i = 0; i < count; i++) {
				ByteBufferBuilder.Result slice = slices.get(i);
				if (slice == null || slice.getClass() != ByteBufferBuilder.Result.class
						|| !(slice instanceof ByteBufferBuilderResultAccess access)) {
					dstPos = startDstPos;
					return slices;
				}
				int len = slice.size();
				if (len < 0) {
					dstPos = startDstPos;
					return slices;
				}
				if (len > dstLim - dstPos) {
					throw new BufferOverflowException();
				}
				if (len == 0) {
					continue;
				}
				long srcAddr = access.ephemera$validatedAddress();
				long dstAddr = dstBase + dstPos;
				// Coalesce contiguous source slices into one memCopy to cut native-call overhead.
				if (srcAddr + len <= dstAddr || dstAddr + len <= srcAddr) {
					if (runLen > 0 && srcAddr == runSrc + runLen && dstAddr == runDst + runLen) {
						runLen += len;
					} else {
						if (runLen > 0) {
							MemoryUtil.memCopy(runSrc, runDst, runLen);
						}
						runSrc = srcAddr;
						runDst = dstAddr;
						runLen = len;
					}
					dstPos += len;
				} else {
					if (runLen > 0) {
						MemoryUtil.memCopy(runSrc, runDst, runLen);
						runLen = 0;
					}
					mappedData.position(dstPos);
					mappedData.put(slice.byteBuffer());
					dstPos = mappedData.position();
				}
			}
			if (runLen > 0) {
				MemoryUtil.memCopy(runSrc, runDst, runLen);
			}
		} finally {
			mappedData.position(dstPos);
		}
		return Collections.emptyList();
	}
}
