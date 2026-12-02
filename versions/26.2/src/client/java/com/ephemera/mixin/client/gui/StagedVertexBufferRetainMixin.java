package com.ephemera.mixin.client.gui;

import com.ephemera.render.backend.StagedDrawExecuteInfoCache;
import com.ephemera.render.gui.StagedVertexBufferRetainAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.RenderSystem;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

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

	@WrapMethod(method = "getExecuteInfo")
	private StagedVertexBuffer.ExecuteInfo ephemera$cacheExecuteInfo(
		StagedVertexBuffer.Draw draw,
		Operation<StagedVertexBuffer.ExecuteInfo> original
	) {
		if (draw instanceof StagedDrawExecuteInfoCache cache) {
			StagedVertexBuffer.ExecuteInfo cached = cache.ephemera$cachedExecuteInfo();
			GpuBuffer vb = this.currentVertexBuffer;
			if (cached != null
				&& vb != null
				&& cached.vertexBuffer() == vb
				&& !vb.isClosed()
				&& cached.indexCount() == cache.ephemera$indexCount()) {
				GpuBuffer ib = cached.indexBuffer();
				boolean ibValid = (this.currentIndexBuffer != null && cache.ephemera$hasQuadSorting())
					? (ib == this.currentIndexBuffer && !ib.isClosed())
					: (ib != null && !ib.isClosed());
				if (ibValid) {
					return cached;
				}
			}
			StagedVertexBuffer.ExecuteInfo built = original.call(draw);
			if (built != null) {
				cache.ephemera$setCachedExecuteInfo(built);
			}
			return built;
		}
		return original.call(draw);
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
