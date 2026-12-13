package com.ephemera.mixin.client.terrain;

import com.ephemera.render.backend.UniformTransformSnapshot;
import com.ephemera.render.terrain.CountedUniformStorage;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.client.renderer.DynamicUniformStorage;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.util.Mth;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Bulk upload into vanilla's ring using the occupied prefix of the terrain batcher's scratch array,
 * plus per-ring-buffer immutable {@link GpuBufferSlice} caching across {@code writeUniform},
 * {@code writeUniforms}, and {@code ephemera$writeUniforms} (~25 MB / 6s fewer slice allocations).
 */
@Mixin(DynamicUniformStorage.class)
abstract class CountedUniformStorageMixin implements CountedUniformStorage {
	@Shadow @Final private int blockSize;
	@Shadow private int nextBlock;
	@Shadow private int capacity;
	@Shadow private MappableRingBuffer ringBuffer;
	@Shadow private DynamicUniformStorage.DynamicUniform lastUniform;
	@Shadow private void resizeBuffers(int size) { throw new AssertionError(); }

	@Unique private static final int EPHEMERA$RING_SLOTS = 3;
	@Unique private static final int EPHEMERA$MAX_CACHED_BLOCKS = 1024;
	@Unique private final GpuBuffer[] ephemera$sliceBuffers = new GpuBuffer[EPHEMERA$RING_SLOTS];
	@Unique private final GpuBufferSlice[][] ephemera$sliceTables = new GpuBufferSlice[EPHEMERA$RING_SLOTS][];
	@Unique private int ephemera$sliceCursor;
	@Unique private UniformTransformSnapshot ephemera$transformKey;

	// Only the last uploaded value participates in vanilla's equality check. Borrowed matrices
	// can change in place before the next call, including after a bulk write. Snapshot on a
	// successful upload, leaving cache hits, failed writes and non-transform uniforms alone.
	@Redirect(method = {"writeUniform", "writeUniforms"}, at = @At(value = "FIELD",
		target = "Lnet/minecraft/client/renderer/DynamicUniformStorage;lastUniform:Lnet/minecraft/client/renderer/DynamicUniformStorage$DynamicUniform;",
		opcode = Opcodes.PUTFIELD), require = 2)
	private void ephemera$rememberUpload(DynamicUniformStorage<?> storage, DynamicUniformStorage.DynamicUniform value) {
		ephemera$cacheUploadedValue(value);
	}

	@Unique
	private void ephemera$cacheUploadedValue(DynamicUniformStorage.DynamicUniform value) {
		if (value instanceof DynamicUniforms.Transform transform) {
			if (ephemera$transformKey == null) ephemera$transformKey = new UniformTransformSnapshot();
			lastUniform = ephemera$transformKey.capture(transform);
		} else {
			lastUniform = value;
		}
	}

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
			tables[slot] = new GpuBufferSlice[Math.max(16, Math.min(EPHEMERA$MAX_CACHED_BLOCKS, Math.max(this.capacity, block + 1)))];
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

	@Redirect(
		method = {"writeUniform", "writeUniforms"},
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/buffers/GpuBuffer;slice(JJ)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;")
	)
	private GpuBufferSlice ephemera$reuseUniformSlice(GpuBuffer buffer, long offset, long length) {
		return ephemera$cachedBlockSlice(buffer, offset, length);
	}

	@Inject(method = {"resizeBuffers", "close"}, at = @At("HEAD"))
	private void ephemera$clearCachedSlices(CallbackInfo ci) {
		Arrays.fill(this.ephemera$sliceBuffers, null);
		Arrays.fill(this.ephemera$sliceTables, null);
		this.ephemera$sliceCursor = 0;
	}

	@Override
	public GpuBufferSlice[] ephemera$writeUniforms(DynamicUniformStorage.DynamicUniform[] uniforms, int count) {
		if (count <= 0) {
			return new GpuBufferSlice[0];
		}
		if (count > capacity - nextBlock) {
			resizeBuffers(Mth.smallestEncompassingPowerOfTwo(Math.max(capacity + 1, nextBlock + count)));
		}
		GpuBuffer buffer = ringBuffer.currentBuffer();
		long start = (long) nextBlock * blockSize;
		GpuBufferSlice[] slices = new GpuBufferSlice[count];
		try (GpuBufferSlice.MappedView view = buffer.slice(start, (long) count * blockSize).map(false, true)) {
			ByteBuffer data = view.data();
			for (int i = 0; i < count; i++) {
				int offset = i * blockSize;
				slices[i] = ephemera$cachedBlockSlice(buffer, start + offset, blockSize);
				uniforms[i].write(data.position(offset));
			}
		}
		nextBlock += count;
		ephemera$cacheUploadedValue(uniforms[count - 1]);
		return slices;
	}
}
