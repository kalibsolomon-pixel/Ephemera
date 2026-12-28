package com.ephemera.platform;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import org.lwjgl.vulkan.VkPhysicalDeviceAntiLagFeaturesAMD;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDevicePresentIdFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDevicePresentModeFifoLatestReadyFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.lwjgl.vulkan.VkPhysicalDeviceSwapchainMaintenance1FeaturesKHR;

/** Optional Vulkan device features Ephemera enables, built with the 26.3 feature-struct API. */
public final class VulkanFeatureDefs {
	private static final VulkanPNextStruct MESH_SHADER_FEATURES = new VulkanPNextStruct(VkPhysicalDeviceMeshShaderFeaturesEXT.class);
	public static final VulkanFeature MESH_SHADER = new VulkanFeature(
		MESH_SHADER_FEATURES, "meshShader", VkPhysicalDeviceMeshShaderFeaturesEXT.MESHSHADER
	);
	public static final VulkanFeature TASK_SHADER = new VulkanFeature(
		MESH_SHADER_FEATURES, "taskShader", VkPhysicalDeviceMeshShaderFeaturesEXT.TASKSHADER
	);
	public static final VulkanFeature DRAW_INDIRECT_COUNT = new VulkanFeature(
		VulkanFeatureSets.VK12_FEATURES_STRUCT, "drawIndirectCount", VkPhysicalDeviceVulkan12Features.DRAWINDIRECTCOUNT
	);
	private static final VulkanPNextStruct FIFO_LATEST_READY_FEATURES = new VulkanPNextStruct(
		VkPhysicalDevicePresentModeFifoLatestReadyFeaturesKHR.class
	);
	public static final VulkanFeature FIFO_LATEST_READY = new VulkanFeature(
		FIFO_LATEST_READY_FEATURES, "presentModeFifoLatestReady",
		VkPhysicalDevicePresentModeFifoLatestReadyFeaturesKHR.PRESENTMODEFIFOLATESTREADY
	);
	/** {@code VK_KHR_present_id}, required by {@code VK_NV_low_latency2} to tie latency markers to presents. */
	private static final VulkanPNextStruct PRESENT_ID_FEATURES = new VulkanPNextStruct(VkPhysicalDevicePresentIdFeaturesKHR.class);
	public static final VulkanFeature PRESENT_ID = new VulkanFeature(
		PRESENT_ID_FEATURES, "presentId", VkPhysicalDevicePresentIdFeaturesKHR.PRESENTID
	);

	private static final VulkanPNextStruct ANTI_LAG_FEATURES = new VulkanPNextStruct(VkPhysicalDeviceAntiLagFeaturesAMD.class);
	public static final VulkanFeature ANTI_LAG = new VulkanFeature(
		ANTI_LAG_FEATURES, "antiLag", VkPhysicalDeviceAntiLagFeaturesAMD.ANTILAG
	);

	private static final VulkanPNextStruct SWAPCHAIN_FEATURES = new VulkanPNextStruct(
		VkPhysicalDeviceSwapchainMaintenance1FeaturesKHR.class
	);
	public static final VulkanFeature SWAPCHAIN_MAINTENANCE = new VulkanFeature(
		SWAPCHAIN_FEATURES, "swapchainMaintenance1", VkPhysicalDeviceSwapchainMaintenance1FeaturesKHR.SWAPCHAINMAINTENANCE1
	);

	private VulkanFeatureDefs() {}
}
