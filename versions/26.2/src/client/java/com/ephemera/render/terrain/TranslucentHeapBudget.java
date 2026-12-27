package com.ephemera.render.terrain;

import com.ephemera.mixin.client.backend.CommandEncoderBackendAccessor;
import com.ephemera.render.backend.VulkanEncoderBridge;
import com.mojang.blaze3d.systems.DeviceType;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaBudget;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

/** The longer idle period is only for discrete Vulkan devices with room to spare. */
final class TranslucentHeapBudget {
	private TranslucentHeapBudget() {}

	static boolean available() {
		var gpu = RenderSystem.tryGetDevice();
		if (gpu == null || gpu.getDeviceInfo().type() != DeviceType.DISCRETE
			|| !"Vulkan".equals(gpu.getDeviceInfo().backendName())
			|| !(gpu.createCommandEncoder() instanceof CommandEncoderBackendAccessor access)
			|| !(access.ephemera$backend() instanceof VulkanEncoderBridge bridge)) return false;
		var device = bridge.ephemera$device();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var memory = VkPhysicalDeviceMemoryProperties.calloc(stack);
			VK12.vkGetPhysicalDeviceMemoryProperties(device.vkDevice().getPhysicalDevice(), memory);
			var budgets = VmaBudget.calloc(VK12.VK_MAX_MEMORY_HEAPS, stack);
			Vma.vmaGetHeapBudgets(device.vma(), budgets);
			for (int i = 0; i < memory.memoryHeapCount(); i++) {
				var heap = memory.memoryHeaps(i);
				if ((heap.flags() & VK12.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) == 0) continue;
				var budget = budgets.get(i);
				if (hasHeadroom(heap.size(), budget.budget(), budget.usage())) return true;
			}
		}
		return false;
	}

	// A pair occupies up to 160 MiB. VMA may only estimate usage by this allocator,
	// so also exclude smaller heaps even when they report 1 GiB of headroom.
	static boolean hasHeadroom(long size, long budget, long used) {
		long gib = 1L << 30;
		return size >= 6 * gib && budget >= gib && used >= 0 && used <= Math.min(size, budget) - gib;
	}
}
