package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.VulkanModernCapabilities;
import com.mojang.blaze3d.util.TransientBlockAllocator;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanTransientMemory;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Optimizes {@code VulkanTransientMemory}:
 * <ul>
 *   <li>On ReBAR / SAM GPUs ({@code useDeviceMemoryForMappedGpuStaging == true}, e.g. RX 9070 XT
 *       and modern RTX), {@code recordGpuMappedCopy} never records any copies, so skips allocating,
 *       beginning, submitting, and ending an empty transient {@code VkCommandBuffer} every frame.</li>
 *   <li>On non-ReBAR GPUs, narrows the trailing staging-copy barrier from
 *       {@code ALL_COMMANDS | MEMORY_READ | MEMORY_WRITE} to a scoped {@code TRANSFER_WRITE}
 *       Synchronization2 barrier.</li>
 *   <li>Uses {@code @Overwrite} instead of cancellable {@code @Inject} hooks to eliminate per-submit
 *       {@code CallbackInfo} allocations.</li>
 * </ul>
 */
@Mixin(VulkanTransientMemory.class)
abstract class VulkanTransientMemoryMixin {
	@Shadow @Final private VulkanCommandEncoder encoder;
	@Shadow @Final private boolean useDeviceMemoryForMappedGpuStaging;
	@Shadow @Final private TransientBlockAllocator<?> cpuBlockAllocator;
	@Shadow @Final private TransientBlockAllocator<?> stagingBlockAllocator;
	@Shadow @Final private TransientBlockAllocator<?> gpuBlockAllocator;
	@Shadow @Final private TransientBlockAllocator<?> gpuMappedBlockAllocator;
	@Shadow private long submitIndex;
	@Shadow private boolean anyCommandRecorded;
	@Shadow private VkCommandBuffer commandBuffer;

	/**
	 * @author Ephemera
	 * @reason Skips empty transient command-buffer begin/execute on ReBAR GPUs without allocating a
	 *         per-submit {@code CallbackInfo}.
	 */
	@Overwrite
	public void beginSubmit() {
		if (useDeviceMemoryForMappedGpuStaging && VulkanModernCapabilities.modernSyncActive()) {
			anyCommandRecorded = false;
			commandBuffer = null;
			return;
		}
		assert this.commandBuffer == null;
		this.commandBuffer = this.encoder.allocateAndBeginTransientCommandBuffer();
		this.encoder.execute(this.commandBuffer);
		this.anyCommandRecorded = false;
	}

	/**
	 * @author Ephemera
	 * @reason Skips ending a null transient command buffer on ReBAR GPUs and narrows non-ReBAR
	 *         staging barriers to Synchronization2 without per-submit {@code CallbackInfo}
	 *         allocations.
	 */
	@Overwrite
	public void endSubmit() {
		this.cpuBlockAllocator.rotate().run();
		Runnable stagingRetire = this.stagingBlockAllocator.rotate();
		this.encoder.queueForDestroy(stagingRetire::run);
		if (this.useDeviceMemoryForMappedGpuStaging) {
			Runnable gpuRetire = this.gpuBlockAllocator.rotate();
			this.encoder.queueForDestroy(gpuRetire::run);
		} else {
			this.gpuBlockAllocator.rotate().run();
		}
		this.gpuMappedBlockAllocator.rotate();

		VkCommandBuffer cmd = this.commandBuffer;
		if (cmd == null) {
			this.submitIndex++;
			return;
		}
		if (this.anyCommandRecorded) {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				ephemera$recordTransientBarrier(cmd, stack);
			}
		}
		VK12.vkEndCommandBuffer(cmd);
		this.commandBuffer = null;
		this.submitIndex++;
	}

	@Unique
	private static void ephemera$recordTransientBarrier(VkCommandBuffer cmd, MemoryStack stack) {
		if (!VulkanModernCapabilities.modernSyncActive()) {
			VulkanCommandEncoder.memoryBarrier(cmd, stack);
			return;
		}
		long dstStage = KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT_KHR
			| KHRSynchronization2.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR
			| KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
			| KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR;
		if (VulkanModernCapabilities.get().meshShaderEnabled()) {
			dstStage |= EXTMeshShader.VK_PIPELINE_STAGE_MESH_SHADER_BIT_EXT;
			if (VulkanModernCapabilities.get().taskShaderEnabled()) {
				dstStage |= EXTMeshShader.VK_PIPELINE_STAGE_TASK_SHADER_BIT_EXT;
			}
		}
		long dstAccess = KHRSynchronization2.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_INDEX_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_VERTEX_ATTRIBUTE_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_UNIFORM_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_TRANSFER_READ_BIT_KHR
			| KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR;
		VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack)
			.sType$Default()
			.srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
			.srcAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
			.dstStageMask(dstStage)
			.dstAccessMask(dstAccess);
		VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
			.sType$Default()
			.pMemoryBarriers(barrier);
		KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep);
	}
}
