package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.ByteBufferBuilderResultAccess;
import com.ephemera.render.backend.StagedDrawSlicePool;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import java.util.ArrayList;
import java.util.List;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates {@code ArrayList.grow} and per-append {@code DirectByteBuffer} allocations in
 * {@code StagedVertexBuffer$Draw}:
 * <ul>
 *   <li>Pools the backing {@code vertexBufferSlices} {@link ArrayList} across frames (returned in
 *       {@code freeVertexData()} and for empty draws in {@code StagedVertexBuffer.endDraw()}).</li>
 *   <li>Reads {@code meshData.vertexBufferSlice().size()} directly instead of calling
 *       {@code meshData.vertexBuffer().remaining()} (which allocates a {@code DirectByteBuffer}
 *       just to query its remaining length).</li>
 * </ul>
 */
@Mixin(targets = "net.minecraft.client.renderer.StagedVertexBuffer$Draw")
abstract class StagedVertexBufferDrawMixin implements StagedDrawSlicePool.ReleasableDraw {
	@Shadow @Final @Mutable private List<ByteBufferBuilder.Result> vertexBufferSlices;
	@Shadow private int vertexBufferSize;
	@Shadow private int vertexCount;
	@Shadow private int indexCount;

	@Unique private boolean ephemera$listPooled;

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"))
	private ArrayList<ByteBufferBuilder.Result> ephemera$acquireSliceList() {
		if (RenderSystem.isOnRenderThread()) {
			ephemera$listPooled = true;
			return StagedDrawSlicePool.acquire();
		}
		return new ArrayList<>(16);
	}

	/**
	 * @author Ephemera
	 * @reason For exact {@link MeshData} instances, validates slice generation identically to
	 *         {@code vertexBuffer()} and reads its length directly without constructing a transient
	 *         {@code DirectByteBuffer} view; subclasses fall back to virtual {@code vertexBuffer()}.
	 */
	@Overwrite
	private void append(MeshData meshData) {
		assert meshData.indexBuffer() == null;
		ByteBufferBuilder.Result slice = meshData.vertexBufferSlice();
		this.vertexBufferSlices.add(slice);
		int sliceSize = (meshData.getClass() == MeshData.class && slice instanceof ByteBufferBuilderResultAccess access)
			? access.ephemera$validatedSize()
			: meshData.vertexBuffer().remaining();
		this.vertexBufferSize += sliceSize;
		this.vertexCount += meshData.drawState().vertexCount();
		this.indexCount += meshData.drawState().indexCount();
	}

	@Inject(method = "freeVertexData", at = @At("TAIL"))
	private void ephemera$returnSliceListOnFree(CallbackInfo ci) {
		ephemera$releaseSliceList();
	}

	@Override
	public void ephemera$releaseSliceList() {
		if (ephemera$listPooled && RenderSystem.isOnRenderThread()) {
			ephemera$listPooled = false;
			if (vertexBufferSlices instanceof ArrayList<ByteBufferBuilder.Result> list) {
				vertexBufferSlices = List.of();
				StagedDrawSlicePool.release(list);
			}
		}
	}
}
