package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.render.BufferViewCache;
import com.ephemera.render.backend.VulkanBufferViews;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalLongRef;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuBuffer;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import static org.lwjgl.vulkan.VK12.vkDestroyBufferView;

@Mixin(VulkanGpuBuffer.Direct.class)
abstract class VulkanDirectBufferMixin implements VulkanBufferViews {
	@Shadow @Final protected VulkanDevice device;
	@Shadow private int mappingRefCount;
	@Shadow public abstract boolean isClosed();

	@Unique private static final int EPHEMERA$RING_SLOTS = 256;
	@Unique private static final int EPHEMERA$RING_MASK = EPHEMERA$RING_SLOTS - 1;

	@Unique private BufferViewCache ephemera$views;
	@Unique private long ephemera$mappedPtr;
	@Unique private ByteBuffer ephemera$cachedBuf;
	@Unique private long ephemera$cachedOffset = -1L;
	@Unique private GpuBufferSlice ephemera$cachedSlice;
	@Unique private long ephemera$cachedSliceLen = -1L;
	@Unique private PersistentUnmap ephemera$reusableUnmap;
	// Lazily allocated 32-slot direct-mapped cache for ring buffers mapped at many aligned offsets.
	@Unique private long[] ephemera$ringOffsets;
	@Unique private ByteBuffer[] ephemera$ringBufs;
	@Unique private GpuBufferSlice[] ephemera$ringSlices;
	@Unique private long[] ephemera$ringSliceLens;

	// The allocation runs before super(), so the constructor-local pointer is stored at return.
	@WrapOperation(method = "<init>(Lcom/mojang/blaze3d/vulkan/VulkanDevice;Ljava/util/function/Supplier;IJZ)V",
		at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/util/vma/Vma;vmaCreateBuffer(JLorg/lwjgl/vulkan/VkBufferCreateInfo;"
			+ "Lorg/lwjgl/util/vma/VmaAllocationCreateInfo;Ljava/nio/LongBuffer;Lorg/lwjgl/PointerBuffer;"
			+ "Lorg/lwjgl/util/vma/VmaAllocationInfo;)I"))
	private static int ephemera$createMappedBuffer(long allocator, VkBufferCreateInfo bufferInfo,
			VmaAllocationCreateInfo allocInfo, LongBuffer buffer, PointerBuffer allocation, VmaAllocationInfo outInfo,
			Operation<Integer> original, @Share("mappedPtr") LocalLongRef mappedPtr) {
		int flags = allocInfo.flags();
		// VMA's automatic memory selection requires a host access flag for mapped allocations.
		int hostAccess = Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
			| Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT;
		if (outInfo != null || (flags & hostAccess) == 0
				|| (allocInfo.requiredFlags() & VK12.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) == 0
				|| !EphemeraCommon.config().backendVulkanModernGpu) {
			return original.call(allocator, bufferInfo, allocInfo, buffer, allocation, outInfo);
		}
		allocInfo.flags(flags | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VmaAllocationInfo info = VmaAllocationInfo.calloc(stack);
			int result = original.call(allocator, bufferInfo, allocInfo, buffer, allocation, info);
			if (result == VK12.VK_SUCCESS) {
				mappedPtr.set(info.pMappedData());
			}
			return result;
		}
	}

	@Inject(method = "<init>(Lcom/mojang/blaze3d/vulkan/VulkanDevice;Ljava/util/function/Supplier;IJZ)V",
		at = @At("RETURN"))
	private void ephemera$storeMappedPointer(CallbackInfo ci, @Share("mappedPtr") LocalLongRef mappedPtr) {
		ephemera$mappedPtr = mappedPtr.get();
	}

	@WrapMethod(method = "map(JJZZ)Lcom/mojang/blaze3d/buffers/GpuBufferSlice$MappedView;")
	private GpuBufferSlice.MappedView ephemera$mapPersistent(long offset, long length, boolean read, boolean write,
			Operation<GpuBufferSlice.MappedView> original) {
		if (ephemera$mappedPtr == 0L) {
			return original.call(offset, length, read, write);
		}
		if (isClosed()) {
			throw new IllegalStateException("Buffer already closed");
		}
		if (!read && !write) {
			throw new IllegalArgumentException("At least read or write must be true");
		}
		VulkanGpuBuffer self = (VulkanGpuBuffer) (Object) this;
		int usage = self.usage();
		if (read && (usage & GpuBuffer.USAGE_MAP_READ) == 0) {
			throw new IllegalStateException("Buffer is not readable");
		}
		if (write && (usage & GpuBuffer.USAGE_MAP_WRITE) == 0) {
			throw new IllegalStateException("Buffer is not writable");
		}
		long size = self.size();
		if (offset + length > size) {
			throw new IllegalArgumentException("Cannot map more data than this buffer can hold (attempting to map "
				+ length + " bytes at offset " + offset + " from " + size + " size buffer)");
		}
		if (length > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Mapping buffer slice larger than 2GB is not supported");
		}
		if (offset < 0 || length < 0) {
			throw new IllegalArgumentException("Offset or length must be positive integer values");
		}

		int len = (int) length;
		ByteBuffer data;
		GpuBufferSlice slice;
		PersistentUnmap unmap;
		if (mappingRefCount == 0) {
			if (ephemera$ringOffsets != null) {
				int slot = (int) (((offset >>> 6) ^ (offset >>> 12)) & EPHEMERA$RING_MASK);
				ByteBuffer cached = ephemera$ringBufs[slot];
				if (cached != null && ephemera$ringOffsets[slot] == offset && cached.capacity() >= len) {
					cached.clear();
					cached.limit(len);
					data = cached;
				} else {
					ByteBuffer wrapped = MemoryUtil.memByteBuffer(ephemera$mappedPtr + offset, len);
					ephemera$ringOffsets[slot] = offset;
					ephemera$ringBufs[slot] = wrapped;
					ephemera$ringSlices[slot] = null;
					ephemera$ringSliceLens[slot] = -1L;
					data = wrapped;
				}
				GpuBufferSlice cachedSlice = ephemera$ringSlices[slot];
				if (cachedSlice != null && ephemera$ringSliceLens[slot] == length) {
					slice = cachedSlice;
				} else {
					slice = self.slice(offset, length);
					ephemera$ringSlices[slot] = slice;
					ephemera$ringSliceLens[slot] = length;
				}
			} else {
				ByteBuffer cached = ephemera$cachedBuf;
				if (cached != null && ephemera$cachedOffset == offset && cached.capacity() >= len) {
					cached.clear();
					cached.limit(len);
					data = cached;
					GpuBufferSlice cachedSlice = ephemera$cachedSlice;
					if (cachedSlice != null && ephemera$cachedSliceLen == length) {
						slice = cachedSlice;
					} else {
						slice = self.slice(offset, length);
						ephemera$cachedSlice = slice;
						ephemera$cachedSliceLen = length;
					}
				} else if (cached != null && ephemera$cachedOffset != offset) {
					// Second distinct offset seen: promote to 32-slot direct-mapped cache for ring buffers.
					ephemera$ringOffsets = new long[EPHEMERA$RING_SLOTS];
					java.util.Arrays.fill(ephemera$ringOffsets, -1L);
					ephemera$ringBufs = new ByteBuffer[EPHEMERA$RING_SLOTS];
					ephemera$ringSlices = new GpuBufferSlice[EPHEMERA$RING_SLOTS];
					ephemera$ringSliceLens = new long[EPHEMERA$RING_SLOTS];
					int prevSlot = (int) (((ephemera$cachedOffset >>> 6) ^ (ephemera$cachedOffset >>> 12)) & EPHEMERA$RING_MASK);
					ephemera$ringOffsets[prevSlot] = ephemera$cachedOffset;
					ephemera$ringBufs[prevSlot] = cached;
					ephemera$ringSlices[prevSlot] = ephemera$cachedSlice;
					ephemera$ringSliceLens[prevSlot] = ephemera$cachedSliceLen;
					ephemera$cachedBuf = null;
					ephemera$cachedSlice = null;
					ephemera$cachedOffset = -1L;
					ephemera$cachedSliceLen = -1L;

					int slot = (int) (((offset >>> 6) ^ (offset >>> 12)) & EPHEMERA$RING_MASK);
					ByteBuffer wrapped = MemoryUtil.memByteBuffer(ephemera$mappedPtr + offset, len);
					slice = self.slice(offset, length);
					ephemera$ringOffsets[slot] = offset;
					ephemera$ringBufs[slot] = wrapped;
					ephemera$ringSlices[slot] = slice;
					ephemera$ringSliceLens[slot] = length;
					data = wrapped;
				} else {
					// First map (often offset == 0): wrap entire buffer once for prefix reuse.
					int wrapLen = (offset == 0L && size <= Integer.MAX_VALUE) ? (int) size : len;
					ByteBuffer wrapped = MemoryUtil.memByteBuffer(ephemera$mappedPtr + offset, wrapLen);
					wrapped.limit(len);
					slice = self.slice(offset, length);
					ephemera$cachedBuf = wrapped;
					ephemera$cachedOffset = offset;
					ephemera$cachedSlice = slice;
					ephemera$cachedSliceLen = length;
					data = wrapped;
				}
			}
			PersistentUnmap reusable = ephemera$reusableUnmap;
			if (reusable == null) {
				reusable = new PersistentUnmap(this);
				ephemera$reusableUnmap = reusable;
			} else {
				reusable.reopen();
			}
			unmap = reusable;
		} else {
			data = MemoryUtil.memByteBuffer(ephemera$mappedPtr + offset, len);
			slice = self.slice(offset, length);
			unmap = new PersistentUnmap(this);
		}
		mappingRefCount++;
		return new GpuBufferSlice.MappedView(slice, data, unmap);
	}

	@Unique
	void ephemera$decMapRef() {
		mappingRefCount--;
	}

	private static final class PersistentUnmap implements Runnable {
		private final VulkanDirectBufferMixin owner;
		private boolean closed;

		PersistentUnmap(VulkanDirectBufferMixin owner) {
			this.owner = owner;
		}

		void reopen() {
			this.closed = false;
		}

		@Override
		public void run() {
			if (!closed) {
				closed = true;
				owner.ephemera$decMapRef();
			}
		}
	}

	@Override
	public BufferViewCache ephemera$bufferViews() {
		if (ephemera$views == null) {
			ephemera$views = new BufferViewCache(16);
		}
		return ephemera$views;
	}

	@Inject(method = "destroy", at = @At("HEAD"))
	private void ephemera$destroyViews(CallbackInfo ci) {
		ephemera$mappedPtr = 0L;
		ephemera$cachedBuf = null;
		ephemera$cachedOffset = -1L;
		ephemera$cachedSlice = null;
		ephemera$cachedSliceLen = -1L;
		ephemera$ringOffsets = null;
		ephemera$ringBufs = null;
		ephemera$ringSlices = null;
		ephemera$ringSliceLens = null;
		// close() queues this destroy() after submitted users retire. Views must die before the VkBuffer.
		if (ephemera$views != null) {
			VkDevice nativeDevice = device.vkDevice();
			ephemera$views.destroyAll(view -> vkDestroyBufferView(nativeDevice, view, null));
			ephemera$views = null;
		}
	}
}
