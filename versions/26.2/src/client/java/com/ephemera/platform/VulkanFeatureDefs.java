package com.ephemera.platform;

import com.mojang.blaze3d.vulkan.VulkanBackend;
import com.mojang.blaze3d.vulkan.init.VulkanFeature;
import com.mojang.blaze3d.vulkan.init.VulkanPNextStruct;
import org.lwjgl.vulkan.AMDAntiLag;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRPresentModeFifoLatestReady;
import org.lwjgl.vulkan.VkPhysicalDeviceAntiLagFeaturesAMD;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDevicePresentIdFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDevicePresentModeFifoLatestReadyFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.lwjgl.vulkan.VkPhysicalDeviceSwapchainMaintenance1FeaturesKHR;
import org.lwjgl.vulkan.KHRSwapchainMaintenance1;

/** Optional Vulkan device features Ephemera enables, built with the 26.2 feature-struct API. */
public final class VulkanFeatureDefs {
	private static final VulkanPNextStruct MESH_SHADER_FEATURES = new VulkanPNextStruct(
		EXTMeshShader.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MESH_SHADER_FEATURES_EXT,
		VkPhysicalDeviceMeshShaderFeaturesEXT.SIZEOF
	);
	public static final VulkanFeature MESH_SHADER = new VulkanFeature(
		MESH_SHADER_FEATURES, "meshShader", VkPhysicalDeviceMeshShaderFeaturesEXT.MESHSHADER
	);
	public static final VulkanFeature TASK_SHADER = new VulkanFeature(
		MESH_SHADER_FEATURES, "taskShader", VkPhysicalDeviceMeshShaderFeaturesEXT.TASKSHADER
	);
	public static final VulkanFeature DRAW_INDIRECT_COUNT = new VulkanFeature(
		VulkanBackend.VK12_FEATURES_STRUCT, "drawIndirectCount", VkPhysicalDeviceVulkan12Features.DRAWINDIRECTCOUNT
	);
	private static final VulkanPNextStruct FIFO_LATEST_READY_FEATURES = new VulkanPNextStruct(
		KHRPresentModeFifoLatestReady.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_MODE_FIFO_LATEST_READY_FEATURES_KHR,
		VkPhysicalDevicePresentModeFifoLatestReadyFeaturesKHR.SIZEOF
	);
	public static final VulkanFeature FIFO_LATEST_READY = new VulkanFeature(
		FIFO_LATEST_READY_FEATURES, "presentModeFifoLatestReady",
		VkPhysicalDevicePresentModeFifoLatestReadyFeaturesKHR.PRESENTMODEFIFOLATESTREADY
	);
	/** {@code VK_KHR_present_id}, required by {@code VK_NV_low_latency2} to tie latency markers to presents. */
	private static final VulkanPNextStruct PRESENT_ID_FEATURES = new VulkanPNextStruct(
		KHRPresentId.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PRESENT_ID_FEATURES_KHR,
		VkPhysicalDevicePresentIdFeaturesKHR.SIZEOF
	);
	public static final VulkanFeature PRESENT_ID = new VulkanFeature(
		PRESENT_ID_FEATURES, "presentId", VkPhysicalDevicePresentIdFeaturesKHR.PRESENTID
	);

	private static final VulkanPNextStruct ANTI_LAG_FEATURES = new VulkanPNextStruct(
		AMDAntiLag.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ANTI_LAG_FEATURES_AMD,
		VkPhysicalDeviceAntiLagFeaturesAMD.SIZEOF
	);
	public static final VulkanFeature ANTI_LAG = new VulkanFeature(
		ANTI_LAG_FEATURES, "antiLag", VkPhysicalDeviceAntiLagFeaturesAMD.ANTILAG
	);

	private static final VulkanPNextStruct SWAPCHAIN_FEATURES = new VulkanPNextStruct(
		KHRSwapchainMaintenance1.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SWAPCHAIN_MAINTENANCE_1_FEATURES_KHR,
		VkPhysicalDeviceSwapchainMaintenance1FeaturesKHR.SIZEOF
	);
	public static final VulkanFeature SWAPCHAIN_MAINTENANCE = new VulkanFeature(
		SWAPCHAIN_FEATURES, "swapchainMaintenance1", VkPhysicalDeviceSwapchainMaintenance1FeaturesKHR.SWAPCHAINMAINTENANCE1
	);

	private VulkanFeatureDefs() {}
}
