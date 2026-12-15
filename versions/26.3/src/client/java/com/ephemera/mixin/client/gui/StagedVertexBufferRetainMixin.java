package com.ephemera.mixin.client.gui;

import com.ephemera.render.backend.StagedDrawExecuteInfoCache;
import com.ephemera.render.gui.StagedVertexBufferRetainAccess;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 26.3 version of {@code StagedVertexBufferRetainMixin}: reuses 7-arg
 * {@link StagedVertexBuffer.ExecuteInfo} records via the 4-slot ring on each
 * {@link StagedVertexBuffer.Draw} without MixinExtras {@code @WrapMethod} lambda allocations.
 */
@Mixin(StagedVertexBuffer.class)
abstract class StagedVertexBufferRetainMixin implements StagedVertexBufferRetainAccess {
	@Unique private static final MethodHandle EPHEMERA$STAGING_POOL_GETTER = ephemera$resolveStagingPoolGetter();

	@Shadow private GpuBuffer currentVertexBuffer;
	@Shadow private GpuBuffer currentIndexBuffer;

	@Unique
	private static MethodHandle ephemera$resolveStagingPoolGetter() {
		try {
			Class<?> poolClass = Class.forName("net.minecraft.client.renderer.StagedVertexBuffer$GpuBufferPool");
			return MethodHandles.lookup().findGetter(StagedVertexBuffer.class, "stagingGpuBufferPool", poolClass);
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	@Redirect(
		method = "getExecuteInfo",
		at = @At(value = "NEW", target = "net/minecraft/client/renderer/StagedVertexBuffer$ExecuteInfo")
	)
	private StagedVertexBuffer.ExecuteInfo ephemera$reuseExecuteInfo(
		GpuBuffer vertexBuffer,
		GpuBuffer customIndexBuffer,
		IndexType indexType,
		int baseVertex,
		int firstIndex,
		int indexCount,
		PrimitiveTopology topology,
		@Local(argsOnly = true) StagedVertexBuffer.Draw draw
	) {
		if (draw instanceof StagedDrawExecuteInfoCache cache) {
			StagedVertexBuffer.ExecuteInfo hit = cache.ephemera$findExecuteInfo(
				vertexBuffer, customIndexBuffer, indexType, baseVertex, firstIndex, indexCount, topology);
			if (hit != null) {
				return hit;
			}
			StagedVertexBuffer.ExecuteInfo created = new StagedVertexBuffer.ExecuteInfo(
				vertexBuffer, customIndexBuffer, indexType, baseVertex, firstIndex, indexCount, topology);
			cache.ephemera$storeExecuteInfo(created, customIndexBuffer, topology);
			return created;
		}
		return new StagedVertexBuffer.ExecuteInfo(
			vertexBuffer, customIndexBuffer, indexType, baseVertex, firstIndex, indexCount, topology);
	}

	@Override
	public boolean ephemera$hasLiveUploadedBuffer() {
		GpuBuffer vb = this.currentVertexBuffer;
		if (vb == null || vb.isClosed()) {
			return false;
		}
		GpuBuffer ib = this.currentIndexBuffer;
		return ib == null || !ib.isClosed();
	}

	@Override
	public void ephemera$endStagingFrame() {
		try {
			Object pool = EPHEMERA$STAGING_POOL_GETTER.invoke(this);
			if (pool instanceof PoolEndFrame endFrame) {
				endFrame.ephemera$endFrame(RenderSystem.getDevice());
			}
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}
}
