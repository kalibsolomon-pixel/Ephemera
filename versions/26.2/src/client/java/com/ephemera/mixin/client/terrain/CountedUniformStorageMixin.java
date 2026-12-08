package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.CountedUniformStorage;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.DynamicUniformStorage;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Bulk upload into vanilla's ring using the occupied prefix of the terrain batcher's scratch array. */
@Mixin(DynamicUniformStorage.class)
abstract class CountedUniformStorageMixin implements CountedUniformStorage {
	@Shadow @Final private int blockSize;
	@Shadow private int nextBlock;
	@Shadow private int capacity;
	@Shadow private MappableRingBuffer ringBuffer;
	@Shadow private DynamicUniformStorage.DynamicUniform lastUniform;
	@Shadow private void resizeBuffers(int size) { throw new AssertionError(); }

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
				slices[i] = buffer.slice(start + offset, blockSize);
				uniforms[i].write(data.position(offset));
			}
		}
		nextBlock += count;
		lastUniform = uniforms[count - 1];
		return slices;
	}
}
