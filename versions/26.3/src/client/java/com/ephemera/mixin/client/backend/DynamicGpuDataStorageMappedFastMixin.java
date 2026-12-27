package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.SubmitDepth;
import com.ephemera.render.backend.DynamicGpuDataTransformFast;
import com.ephemera.render.backend.VulkanPersistentWriteAccess;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.client.renderer.DynamicGpuDataStorage;
import net.minecraft.client.renderer.DynamicGpuDataStorageMapped;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Port of MC 26.2's {@code CountedUniformStorageMixin} slice cache to MC 26.3's
 * {@link DynamicGpuDataStorageMapped}, plus a zero-allocation value-snapshotting fast path for
 * {@code DynamicGpuData.Transform} writes:
 * <ul>
 *   <li>Caches immutable per-block {@link GpuBufferSlice} instances across the 3- or 4-buffer ring
 *       (~16 MB / 8s eliminated).</li>
 *   <li>Compares and snapshots {@code Transform} matrices/vectors by value instead of holding
 *       caller references in {@code lastData}, allowing {@code RenderType.prepare()} and
 *       {@code QuadParticleFeatureRenderer.finishPrepare()} to reuse a scratch {@code Matrix4f}
 *       without aliasing bugs and eliminating {@code DynamicGpuData$Transform} +
 *       {@code Std140Builder} allocations.</li>
 * </ul>
 */
@Mixin(DynamicGpuDataStorageMapped.class)
abstract class DynamicGpuDataStorageMappedFastMixin<T extends DynamicGpuDataStorage.DynamicGpuData>
		implements DynamicGpuDataTransformFast {
	// MappableRingBufferDepthMixin expands the uniform ring to SubmitDepth.MAX + 1 buffers.
	@Unique private static final int EPHEMERA$RING_SLOTS = SubmitDepth.MAX + 1;
	@Unique private static final int EPHEMERA$MAX_CACHED_BLOCKS = 1024;
	@Unique private static final int EPHEMERA$TRANSFORM_BYTES = 156;

	@Shadow @Final private static Logger LOGGER;
	@Shadow @Final private int blockSize;
	@Shadow @Final private String label;
	@Shadow private MappableRingBuffer ringBuffer;
	@Shadow private int nextBlock;
	@Shadow private int capacity;
	@Shadow private T lastData;
	@Shadow private void resizeBuffers(int newCapacity) { throw new AssertionError(); }

	@Unique private final GpuBuffer[] ephemera$sliceBuffers = new GpuBuffer[EPHEMERA$RING_SLOTS];
	@Unique private final GpuBufferSlice[][] ephemera$sliceTables = new GpuBufferSlice[EPHEMERA$RING_SLOTS][];
	@Unique private int ephemera$sliceCursor;

	@Unique private final Matrix4f ephemera$lastModelView = new Matrix4f();
	@Unique private final Vector4f ephemera$lastColor = new Vector4f();
	@Unique private final Vector3f ephemera$lastOffset = new Vector3f();
	@Unique private final Matrix4f ephemera$lastTexture = new Matrix4f();
	@Unique private boolean ephemera$hasLastTransform;

	@Unique
	private GpuBufferSlice ephemera$cachedBlockSlice(GpuBuffer buffer, long offset, long length) {
		int bs = this.blockSize;
		if (bs <= 0 || length != bs || offset < 0L) {
			return buffer.slice(offset, length);
		}
		long blockLong = offset / bs;
		if (blockLong * bs != offset || blockLong >= EPHEMERA$MAX_CACHED_BLOCKS) {
			return buffer.slice(offset, length);
		}
		int block = (int) blockLong;
		GpuBuffer[] bufs = this.ephemera$sliceBuffers;
		GpuBufferSlice[][] tables = this.ephemera$sliceTables;
		int slot = -1;
		for (int i = 0; i < EPHEMERA$RING_SLOTS; i++) {
			if (bufs[i] == buffer) {
				slot = i;
				break;
			}
		}
		if (slot < 0) {
			slot = this.ephemera$sliceCursor;
			this.ephemera$sliceCursor = (slot + 1) % EPHEMERA$RING_SLOTS;
			bufs[slot] = buffer;
			tables[slot] = new GpuBufferSlice[Math.max(16,
				Math.min(EPHEMERA$MAX_CACHED_BLOCKS, Math.max(this.capacity, block + 1)))];
		}
		GpuBufferSlice[] table = tables[slot];
		if (block >= table.length) {
			int nextLen = Math.min(EPHEMERA$MAX_CACHED_BLOCKS, Math.max(block + 1, table.length << 1));
			table = Arrays.copyOf(table, nextLen);
			tables[slot] = table;
		}
		GpuBufferSlice slice = table[block];
		if (slice == null) {
			slice = buffer.slice(offset, length);
			table[block] = slice;
		}
		return slice;
	}

	/**
	 * @author Ephemera
	 * @reason Writes directly into persistently mapped Vulkan ring buffers without allocating
	 *         transient {@code GpuBufferSlice$MappedView} or {@code PersistentUnmap} wrappers,
	 *         while reusing cached per-block slices.
	 */
	@Overwrite
	public GpuBufferSlice writeData(T data) {
		if (this.lastData != null && this.lastData.equals(data)) {
			return ephemera$cachedBlockSlice(
				this.ringBuffer.currentBuffer(),
				(long) (this.nextBlock - 1) * this.blockSize,
				this.blockSize
			);
		}
		if (this.nextBlock >= this.capacity) {
			int nextCap = this.capacity * 2;
			LOGGER.info("Resizing {}, capacity limit of {} reached during a single frame. New capacity will be {}.",
				this.label, this.capacity, nextCap);
			this.resizeBuffers(nextCap);
		}
		long offset = (long) this.nextBlock * this.blockSize;
		GpuBuffer current = this.ringBuffer.currentBuffer();
		GpuBufferSlice slice = ephemera$cachedBlockSlice(current, offset, this.blockSize);
		ByteBuffer persistent = current instanceof VulkanPersistentWriteAccess pbuf
			? pbuf.ephemera$borrowPersistentWrite(offset, this.blockSize)
			: null;
		if (persistent != null) {
			try {
				data.write(persistent);
			} finally {
				((VulkanPersistentWriteAccess) current).ephemera$releasePersistentWrite();
			}
		} else {
			try (GpuBufferSlice.MappedView view = com.ephemera.render.backend.GlWriteLease.map(slice, false, true)) {
				data.write(view.data());
			}
		}
		this.nextBlock++;
		this.lastData = data;
		return slice;
	}

	@Redirect(
		method = "writeData([Lnet/minecraft/client/renderer/DynamicGpuDataStorage$DynamicGpuData;)[Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;",
		at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/buffers/GpuBuffer;slice(JJ)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;")
	)
	private GpuBufferSlice ephemera$reuseMappedSlice(GpuBuffer buffer, long offset, long length) {
		return ephemera$cachedBlockSlice(buffer, offset, length);
	}

	@Inject(method = {"resizeBuffers", "close"}, at = @At("HEAD"))
	private void ephemera$clearCachesOnResizeOrClose(CallbackInfo ci) {
		this.ephemera$hasLastTransform = false;
		Arrays.fill(this.ephemera$sliceBuffers, null);
		Arrays.fill(this.ephemera$sliceTables, null);
		this.ephemera$sliceCursor = 0;
	}

	@Override
	public GpuBufferSlice ephemera$writeTransformFast(Matrix4fc modelView, Vector4fc colorModulator,
			Vector3fc modelOffset, Matrix4fc textureMatrix) {
		// Invariant: nextBlock > 0 proves neither endFrame() nor resizeBuffers() reset the ring,
		// and lastData == null proves no generic writeData*() ran since the last fast transform write.
		if (this.ephemera$hasLastTransform
				&& this.nextBlock > 0
				&& this.lastData == null
				&& this.ephemera$lastModelView.equals(modelView)
				&& this.ephemera$lastTexture.equals(textureMatrix)
				&& this.ephemera$lastColor.equals(colorModulator)
				&& this.ephemera$lastOffset.equals(modelOffset)) {
			GpuBuffer current = this.ringBuffer.currentBuffer();
			long prevOffset = (long) (this.nextBlock - 1) * this.blockSize;
			return ephemera$cachedBlockSlice(current, prevOffset, this.blockSize);
		}
		if (this.nextBlock >= this.capacity) {
			int nextCap = this.capacity * 2;
			LOGGER.info("Resizing {}, capacity limit of {} reached during a single frame. New capacity will be {}.",
				this.label, this.capacity, nextCap);
			this.resizeBuffers(nextCap);
		}
		long offset = (long) this.nextBlock * this.blockSize;
		GpuBuffer current = this.ringBuffer.currentBuffer();
		GpuBufferSlice slice = ephemera$cachedBlockSlice(current, offset, this.blockSize);
		ByteBuffer persistent = current instanceof VulkanPersistentWriteAccess pbuf
			? pbuf.ephemera$borrowPersistentWrite(offset, this.blockSize)
			: null;
		if (persistent != null) {
			try {
				ephemera$writeTransformBytes(persistent, modelView, colorModulator, modelOffset, textureMatrix);
			} finally {
				((VulkanPersistentWriteAccess) current).ephemera$releasePersistentWrite();
			}
		} else {
			try (GpuBufferSlice.MappedView view = com.ephemera.render.backend.GlWriteLease.map(slice, false, true)) {
				ephemera$writeTransformBytes(view.data(), modelView, colorModulator, modelOffset, textureMatrix);
			}
		}
		this.nextBlock++;
		this.lastData = null;
		this.ephemera$lastModelView.set(modelView);
		this.ephemera$lastColor.set(colorModulator);
		this.ephemera$lastOffset.set(modelOffset);
		this.ephemera$lastTexture.set(textureMatrix);
		this.ephemera$hasLastTransform = true;
		return slice;
	}

	@Unique
	private static void ephemera$writeTransformBytes(ByteBuffer buf, Matrix4fc modelView, Vector4fc colorModulator,
			Vector3fc modelOffset, Matrix4fc textureMatrix) {
		int base = buf.position();
		// Exact std140 layout of DynamicGpuData$Transform.write:
		// mat4 modelView (0..64), mat4 textureMatrix (64..128), vec4 colorModulator (128..144), vec3 modelOffset (144..156)
		modelView.get(base, buf);
		textureMatrix.get(base + 64, buf);
		colorModulator.get(base + 128, buf);
		modelOffset.get(base + 144, buf);
		buf.position(base + EPHEMERA$TRANSFORM_BYTES);
	}

	@Redirect(method = "writeData([Lnet/minecraft/client/renderer/DynamicGpuDataStorage$DynamicGpuData;)[Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;",
		at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;map(ZZ)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice$MappedView;"))
	private GpuBufferSlice.MappedView ephemera$mapBulkWrite(GpuBufferSlice slice, boolean read, boolean write) {
		return com.ephemera.render.backend.GlWriteLease.map(slice, read, write);
	}
}
