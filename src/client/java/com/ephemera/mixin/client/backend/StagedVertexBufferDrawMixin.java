package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.ByteBufferBuilderPoolAccess;
import com.ephemera.render.backend.ByteBufferBuilderResultAccess;
import com.ephemera.render.backend.StagedDrawDirectAppend;
import com.ephemera.render.backend.StagedDrawExecuteInfoCache;
import com.ephemera.render.backend.StagedDrawSlicePool;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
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
 * Eliminates {@code ArrayList.grow}, per-append {@code DirectByteBuffer}, and per-frame
 * {@code ExecuteInfo} allocations in {@code StagedVertexBuffer$Draw}:
 * <ul>
 *   <li>Pools the backing {@code vertexBufferSlices} {@link ArrayList} across frames.</li>
 *   <li>Reads {@code meshData.vertexBufferSlice().size()} directly instead of calling
 *       {@code meshData.vertexBuffer().remaining()}.</li>
 *   <li>Caches up to 4 immutable {@link StagedVertexBuffer.ExecuteInfo} records across both
 *       retained GUI frames and rotating multi-buffered GPU vertex/index pools.</li>
 * </ul>
 */
@Mixin(targets = "net.minecraft.client.renderer.StagedVertexBuffer$Draw")
abstract class StagedVertexBufferDrawMixin implements StagedDrawSlicePool.ReleasableDraw, StagedDrawExecuteInfoCache, StagedDrawDirectAppend {
	@Shadow @Final @Mutable private List<ByteBufferBuilder.Result> vertexBufferSlices;
	@Shadow @Final @Mutable private VertexSorting quadSorting;
	@Shadow private int vertexBufferSize;
	@Shadow private int vertexCount;
	@Shadow private int indexCount;
	@Shadow private int vertexOffset;
	@Shadow private int indexOffset;

	@Unique private boolean ephemera$listPooled;
	@Unique private StagedVertexBuffer.ExecuteInfo[] ephemera$execRing;
	@Unique private Object[] ephemera$execIndexBufs;
	@Unique private Object[] ephemera$execTopologies;
	@Unique private int ephemera$execCursor;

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

	@Override
	public void ephemera$appendDirect(ByteBufferBuilder.Result slice, int sliceSize, int verts, int indices) {
		this.vertexBufferSlices.add(slice);
		this.vertexBufferSize += sliceSize;
		this.vertexCount += verts;
		this.indexCount += indices;
	}

	/**
	 * @author Ephemera
	 * @reason Closes each slice with an indexed loop (avoiding {@code forEach} closure), recycles
	 *         slices owned internally by {@code StagedVertexBuffer} back to their
	 *         {@link ByteBufferBuilder}, and returns the pooled slice list to {@link StagedDrawSlicePool}.
	 */
	@Overwrite
	private void freeVertexData() {
		List<ByteBufferBuilder.Result> slices = this.vertexBufferSlices;
		boolean recycle = RenderSystem.isOnRenderThread();
		for (int i = 0, n = slices.size(); i < n; i++) {
			ByteBufferBuilder.Result slice = slices.get(i);
			slice.close();
			if (recycle && slice instanceof ByteBufferBuilderResultAccess access && access.ephemera$isStagedOwned()) {
				if (access.ephemera$owner() instanceof ByteBufferBuilderPoolAccess pool) {
					pool.ephemera$recycleStagedResult(slice);
				}
			}
		}
		slices.clear();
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

	@Override
	public void ephemera$prepareForReuse(Object quadSorting) {
		this.quadSorting = (VertexSorting) quadSorting;
		this.vertexBufferSize = 0;
		this.vertexCount = 0;
		this.indexCount = 0;
		this.vertexOffset = 0;
		this.indexOffset = 0;
		if (!this.ephemera$listPooled || !(this.vertexBufferSlices instanceof ArrayList<?>)) {
			this.ephemera$listPooled = true;
			this.vertexBufferSlices = StagedDrawSlicePool.acquire();
		} else {
			this.vertexBufferSlices.clear();
		}
	}

	@Override
	public void ephemera$resetForPool() {
		this.quadSorting = null;
		this.vertexBufferSize = 0;
		this.vertexCount = 0;
		this.indexCount = 0;
		this.vertexOffset = 0;
		this.indexOffset = 0;
		ephemera$releaseSliceList();
	}

	@Override
	public StagedVertexBuffer.ExecuteInfo ephemera$findExecuteInfo(
		Object vertexBuffer,
		Object indexBuffer,
		Object indexType,
		int baseVertex,
		int firstIndex,
		int indexCount,
		Object topology
	) {
		StagedVertexBuffer.ExecuteInfo[] ring = this.ephemera$execRing;
		if (ring == null) {
			return null;
		}
		Object[] indexBufs = this.ephemera$execIndexBufs;
		Object[] topos = this.ephemera$execTopologies;
		for (int i = 0; i < EXEC_RING_SIZE; i++) {
			StagedVertexBuffer.ExecuteInfo info = ring[i];
			if (info != null
				&& info.vertexBuffer() == vertexBuffer
				&& indexBufs[i] == indexBuffer
				&& info.indexType() == indexType
				&& info.baseVertex() == baseVertex
				&& info.firstIndex() == firstIndex
				&& info.indexCount() == indexCount
				&& (topos == null || topos[i] == topology)) {
				return info;
			}
		}
		return null;
	}

	@Override
	public void ephemera$storeExecuteInfo(StagedVertexBuffer.ExecuteInfo info, Object indexBuffer, Object topology) {
		StagedVertexBuffer.ExecuteInfo[] ring = this.ephemera$execRing;
		if (ring == null) {
			ring = new StagedVertexBuffer.ExecuteInfo[EXEC_RING_SIZE];
			this.ephemera$execRing = ring;
			this.ephemera$execIndexBufs = new Object[EXEC_RING_SIZE];
			if (topology != null) {
				this.ephemera$execTopologies = new Object[EXEC_RING_SIZE];
			}
		} else if (topology != null && this.ephemera$execTopologies == null) {
			this.ephemera$execTopologies = new Object[EXEC_RING_SIZE];
		}
		int slot = this.ephemera$execCursor & (EXEC_RING_SIZE - 1);
		this.ephemera$execCursor = slot + 1;
		ring[slot] = info;
		this.ephemera$execIndexBufs[slot] = indexBuffer;
		if (this.ephemera$execTopologies != null) {
			this.ephemera$execTopologies[slot] = topology;
		}
	}

	@Override
	public void ephemera$clearExecuteInfoCache() {
		if (this.ephemera$execRing != null) {
			Arrays.fill(this.ephemera$execRing, null);
		}
		if (this.ephemera$execIndexBufs != null) {
			Arrays.fill(this.ephemera$execIndexBufs, null);
		}
		if (this.ephemera$execTopologies != null) {
			Arrays.fill(this.ephemera$execTopologies, null);
		}
		this.ephemera$execCursor = 0;
	}

	@Override
	public int ephemera$indexCount() {
		return this.indexCount;
	}

	@Override
	public boolean ephemera$hasQuadSorting() {
		return this.quadSorting != null;
	}
}
