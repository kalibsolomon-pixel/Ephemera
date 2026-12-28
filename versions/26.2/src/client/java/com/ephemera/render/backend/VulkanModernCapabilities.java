package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.platform.VulkanFeatureDefs;
import com.ephemera.platform.Win32DisplayRuntime;
import com.mojang.blaze3d.vulkan.VulkanPhysicalDevice;
import com.mojang.blaze3d.vulkan.init.VulkanFeature;
import java.util.Collection;
import java.util.Set;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.AMDAntiLag;
import org.lwjgl.vulkan.EXTFullScreenExclusive;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.EXTPresentModeFifoLatestReady;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRPresentModeFifoLatestReady;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.NVLowLatency2;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceAntiLagFeaturesAMD;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDevicePresentIdFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDevicePresentModeFifoLatestReadyFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hardware capabilities detected during Vulkan device creation for modern AMD (RDNA 2/3/4)
 * and NVIDIA (Turing/Ampere/Ada/Blackwell) GPUs.
 *
 * <p>Populated once on the render thread inside {@code VulkanBackend.createDevice}; safe to
 * read from any thread thereafter via volatile publication.
 */
public final class VulkanModernCapabilities {
	public static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Vulkan");

	public static final int VENDOR_AMD = 0x1002;
	public static final int VENDOR_NVIDIA = 0x10DE;
	public static final int VENDOR_INTEL = 0x8086;

	// Built per Minecraft version (the feature struct constructors differ).
	public static final VulkanFeature MESH_SHADER_FEATURE = VulkanFeatureDefs.MESH_SHADER;
	public static final VulkanFeature TASK_SHADER_FEATURE = VulkanFeatureDefs.TASK_SHADER;
	public static final VulkanFeature DRAW_INDIRECT_COUNT_FEATURE = VulkanFeatureDefs.DRAW_INDIRECT_COUNT;
	public static final VulkanFeature FIFO_LATEST_READY_FEATURE = VulkanFeatureDefs.FIFO_LATEST_READY;
	public static final VulkanFeature PRESENT_ID_FEATURE = VulkanFeatureDefs.PRESENT_ID;
	public static final VulkanFeature ANTI_LAG_FEATURE = VulkanFeatureDefs.ANTI_LAG;
	/** Kill switch for Radeon Anti-Lag 2 ({@code -Dephemera.vulkan.amdAntiLag=false}). */
	private static final boolean AMD_ANTI_LAG_ALLOWED =
		!"false".equalsIgnoreCase(System.getProperty("ephemera.vulkan.amdAntiLag"));
	/** Kill switch for the driver-native NVIDIA Reflex path ({@code -Dephemera.vulkan.nvLowLatency=false}). */
	private static final boolean NV_LOW_LATENCY_ALLOWED =
		!"false".equalsIgnoreCase(System.getProperty("ephemera.vulkan.nvLowLatency"));
	/** One startup snapshot for device-extension negotiation and presenter selection. */
	static final String DXGI_MODE = System.getProperty("ephemera.vulkan.dxgiPresent");

	private static volatile boolean swapchainMaintenance1Enabled;
	private static volatile Snapshot current = Snapshot.INACTIVE;
	private static volatile boolean checkpointsBypassed;
	private static volatile String bypassedCheckpointExt;
	private static volatile boolean surfaceCapabilities2Enabled;
	private static volatile boolean externalMemoryWin32Enabled;
	private static volatile boolean addedExternalMemoryWin32;
	private static volatile boolean meshEngineActive;
	private static volatile PresentMode presentMode = PresentMode.UNKNOWN;
	private static volatile boolean canSwitchMailbox;
	private static volatile boolean canSwitchTearFree;

	/** Mode used to create the current swapchain. The compositor can still change scanout. */
	public enum PresentMode {
		UNKNOWN, IMMEDIATE, MAILBOX, FIFO, FIFO_RELAXED, FIFO_LATEST_READY;

		public static PresentMode fromVulkan(int mode) {
			return switch (mode) {
				case KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR -> IMMEDIATE;
				case KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR -> MAILBOX;
				case KHRSurface.VK_PRESENT_MODE_FIFO_KHR -> FIFO;
				case KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR -> FIFO_RELAXED;
				case KHRPresentModeFifoLatestReady.VK_PRESENT_MODE_FIFO_LATEST_READY_KHR -> FIFO_LATEST_READY;
				default -> UNKNOWN;
			};
		}
	}

	public record Snapshot(
		boolean initialized,
		int vendorId,
		String deviceName,
		int apiVersion,
		boolean modernSyncEnabled,
		boolean checkpointsBypassed,
		boolean meshShaderEnabled,
		boolean taskShaderEnabled,
		boolean drawIndirectCountEnabled,
		boolean fullScreenExclusiveEnabled,
		boolean fifoLatestReadyEnabled,
		boolean nvLowLatencyEnabled,
		boolean amdAntiLagEnabled,
		boolean computeSubgroupBallot,
		boolean taskSubgroupBallot,
		int preferredMeshWorkGroupSize,
		int maxMeshOutputVertices,
		int maxMeshOutputPrimitives,
		int maxMeshWorkGroupCountX,
		int maxTaskWorkGroupCountX,
		int maxComputeWorkGroupCountX,
		int maxDrawIndirectCount
	) {
		static final Snapshot INACTIVE = new Snapshot(
			false, 0, "", 0, false, false, false, false, false, false, false, false, false, false, false, 0, 0, 0, 0, 0, 0, 1
		);

		public String vendorLabel() {
			return switch (vendorId) {
				case VENDOR_AMD -> "AMD";
				case VENDOR_NVIDIA -> "NVIDIA";
				case VENDOR_INTEL -> "Intel";
				default -> String.format("0x%04X", vendorId);
			};
		}
	}

	private VulkanModernCapabilities() {}

	private static int workGroupLimit(int countX, int totalCount) {
		return (int) Math.min(Integer.MAX_VALUE, Math.min(Integer.toUnsignedLong(countX), Integer.toUnsignedLong(totalCount)));
	}

	public static Snapshot get() {
		return current;
	}

	public static boolean isVulkanActive() {
		return current.initialized();
	}

	public static boolean modernSyncActive() {
		return current.initialized() && current.modernSyncEnabled() && EphemeraCommon.config().backendVulkanModernGpu;
	}

	/** True when {@code VK_EXT_mesh_shader} was enabled on the Vulkan device and config allows it. */
	public static boolean meshShaderSupportedAndEnabled() {
		EphemeraConfig cfg = EphemeraCommon.config();
		return current.initialized() && current.meshShaderEnabled()
			&& cfg.terrainEngineEnabled && cfg.terrainVulkanMeshShaders;
	}

	public static boolean isMeshEngineActive() {
		return meshEngineActive;
	}

	public static void setMeshEngineActive(boolean active) {
		meshEngineActive = active;
	}

	public static boolean isFifoLatestReadyActive() {
		return presentMode == PresentMode.FIFO_LATEST_READY;
	}

	public static PresentMode presentMode() {
		return presentMode;
	}

	public static void setPresentMode(PresentMode mode) {
		setPresentMode(mode, false);
	}

	public static void setPresentMode(PresentMode mode, boolean switchable) {
		setPresentMode(mode, switchable, false);
	}

	public static void setPresentMode(PresentMode mode, boolean switchable, boolean tearFree) {
		canSwitchTearFree = tearFree;
		canSwitchMailbox = switchable;
		presentMode = mode;
	}

	public static boolean canSwitchMailbox() {
		return canSwitchMailbox;
	}

	public static boolean canSwitchTearFree() {
		return canSwitchTearFree;
	}

	public static boolean useLatestReady(PresentMode requested, boolean mailbox, boolean latestReady,
			boolean tearFree, boolean benchmark) {
		return latestReady && (requested == PresentMode.FIFO
			|| (requested == PresentMode.IMMEDIATE && !mailbox && tearFree && !benchmark));
	}

	public static boolean mailboxChoiceApplies(PresentMode requested, boolean immediate, boolean mailbox) {
		return (requested == PresentMode.IMMEDIATE || requested == PresentMode.MAILBOX)
			&& immediate && mailbox;
	}

	public static void noteCheckpointsBypassed(String extensionName) {
		checkpointsBypassed = true;
		bypassedCheckpointExt = extensionName;
	}

	public static void noteSurfaceCapabilities2Enabled() {
		surfaceCapabilities2Enabled = true;
	}

	public static boolean externalMemoryWin32Enabled() {
		return externalMemoryWin32Enabled;
	}

	/**
	 * Probes optional modern GPU extensions/features on {@code physicalDevice} and adds the
	 * supported ones to {@code extensions} and {@code features} prior to {@code vkCreateDevice}.
	 */
	public static ProbeResult probeAndEnable(Collection<String> extensions,
											 VulkanPhysicalDevice physicalDevice,
											 Set<VulkanFeature> features) {
		EphemeraConfig cfg = EphemeraCommon.config();
		VkPhysicalDevice vkPhys = physicalDevice.vkPhysicalDevice();
		VkPhysicalDeviceProperties props = physicalDevice.vkPhysicalDeviceProperties();
		int vendorId = props.vendorID();
		String deviceName = physicalDevice.deviceName();
		int apiVersion = props.apiVersion();

		boolean meshEnabled = false;
		boolean taskEnabled = false;
		boolean drawIndirectCount = false;
		boolean fullScreenExclusive = false;
		boolean extMemWin32 = false;
		boolean extMemAdded = false;
		boolean fifoLatestReady = false;
		boolean nvLowLatency = false;
		boolean amdAntiLag = false;
		boolean subgroupBallot = false;
		boolean taskSubgroupBallot = false;
		int preferredMeshWg = 32;
		int maxMeshVerts = 0;
		int maxMeshPrims = 0;
		int maxMeshWgX = 0;
		int maxTaskWgX = 0;
		int maxComputeWgX = workGroupLimit(props.limits().maxComputeWorkGroupCount(0), Integer.MAX_VALUE);
		int maxDrawIndirectCount = workGroupLimit(props.limits().maxDrawIndirectCount(), Integer.MAX_VALUE);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			// Query Vulkan 1.1 subgroup properties and optional VK_EXT_mesh_shader properties
			boolean hasMeshExt = cfg.terrainEngineEnabled && cfg.terrainVulkanMeshShaders
				&& physicalDevice.hasDeviceExtension(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME);

			VkPhysicalDeviceSubgroupProperties subgroupProps = VkPhysicalDeviceSubgroupProperties.calloc(stack)
				.sType$Default();
			boolean hasVk13 = apiVersion >= VK13.VK_API_VERSION_1_3;
			VkPhysicalDeviceSubgroupSizeControlProperties subgroupSizeCtrl = hasVk13
				? VkPhysicalDeviceSubgroupSizeControlProperties.calloc(stack).sType$Default()
				: null;
			VkPhysicalDeviceMeshShaderPropertiesEXT meshProps = hasMeshExt
				? VkPhysicalDeviceMeshShaderPropertiesEXT.calloc(stack).sType$Default()
				: null;

			VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default();
			props2.pNext(subgroupProps);
			if (subgroupSizeCtrl != null) {
				subgroupProps.pNext(subgroupSizeCtrl.address());
			}
			if (meshProps != null) {
				if (subgroupSizeCtrl != null) {
					subgroupSizeCtrl.pNext(meshProps.address());
				} else {
					subgroupProps.pNext(meshProps.address());
				}
			}
			VK12.vkGetPhysicalDeviceProperties2(vkPhys, props2);

			int requiredSubgroupOps = VK11.VK_SUBGROUP_FEATURE_BASIC_BIT | VK11.VK_SUBGROUP_FEATURE_BALLOT_BIT;
			subgroupBallot = (subgroupProps.supportedStages() & VK12.VK_SHADER_STAGE_COMPUTE_BIT) != 0
				&& (subgroupProps.supportedOperations() & requiredSubgroupOps) == requiredSubgroupOps;
			// A 32-lane Task workgroup only fits in one subgroup when minSubgroupSize >= 32
			// (AMD RDNA Wave32/64, NVIDIA Warp32). GPUs with SIMD8/16 minSubgroupSize (e.g. Intel Arc)
			// can split a 32-lane workgroup across multiple subgroups and must use the shared-atomic path.
			int minSubgroup = subgroupSizeCtrl != null && subgroupSizeCtrl.minSubgroupSize() > 0
				? subgroupSizeCtrl.minSubgroupSize()
				: (vendorId == VENDOR_INTEL ? 8 : subgroupProps.subgroupSize());
			taskSubgroupBallot = (subgroupProps.supportedStages() & EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT) != 0
				&& (subgroupProps.supportedOperations() & requiredSubgroupOps) == requiredSubgroupOps
				&& subgroupProps.subgroupSize() >= 32
				&& minSubgroup >= 32;

			// Query Vulkan 1.2 drawIndirectCount + VK_EXT_mesh_shader + VK_KHR_present_mode_fifo_latest_ready features
			String fifoLatestExt = physicalDevice.hasDeviceExtension(
				KHRPresentModeFifoLatestReady.VK_KHR_PRESENT_MODE_FIFO_LATEST_READY_EXTENSION_NAME)
				? KHRPresentModeFifoLatestReady.VK_KHR_PRESENT_MODE_FIFO_LATEST_READY_EXTENSION_NAME
				: (physicalDevice.hasDeviceExtension(
					EXTPresentModeFifoLatestReady.VK_EXT_PRESENT_MODE_FIFO_LATEST_READY_EXTENSION_NAME)
					? EXTPresentModeFifoLatestReady.VK_EXT_PRESENT_MODE_FIFO_LATEST_READY_EXTENSION_NAME
					: null);
			VkPhysicalDeviceVulkan12Features vk12Feats = VkPhysicalDeviceVulkan12Features.calloc(stack)
				.sType$Default();
			VkPhysicalDeviceMeshShaderFeaturesEXT meshFeats = hasMeshExt
				? VkPhysicalDeviceMeshShaderFeaturesEXT.calloc(stack).sType$Default()
				: null;
			VkPhysicalDevicePresentModeFifoLatestReadyFeaturesKHR fifoLatestFeats = fifoLatestExt != null
				? VkPhysicalDevicePresentModeFifoLatestReadyFeaturesKHR.calloc(stack).sType$Default()
				: null;
			// VK_NV_low_latency2 (driver-native NVIDIA Reflex) needs VK_KHR_present_id to tie markers to presents.
			boolean hasNvLowLatency = NV_LOW_LATENCY_ALLOWED && cfg.backendVulkanModernGpu
				&& physicalDevice.hasDeviceExtension(NVLowLatency2.VK_NV_LOW_LATENCY_2_EXTENSION_NAME)
				&& physicalDevice.hasDeviceExtension(KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME);
			VkPhysicalDevicePresentIdFeaturesKHR presentIdFeats = hasNvLowLatency
				? VkPhysicalDevicePresentIdFeaturesKHR.calloc(stack).sType$Default()
				: null;
			VkPhysicalDeviceFeatures2 feats2 = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
			feats2.pNext(vk12Feats);
			if (meshFeats != null) {
				vk12Feats.pNext(meshFeats.address());
				if (fifoLatestFeats != null) {
					meshFeats.pNext(fifoLatestFeats.address());
				}
			} else if (fifoLatestFeats != null) {
				vk12Feats.pNext(fifoLatestFeats.address());
			}
			if (presentIdFeats != null) {
				// Prepend so it never disturbs the chain built above.
				presentIdFeats.pNext(feats2.pNext());
				feats2.pNext(presentIdFeats.address());
			}
			VkPhysicalDeviceAntiLagFeaturesAMD antiLagFeats = AMD_ANTI_LAG_ALLOWED && cfg.backendVulkanModernGpu
				&& physicalDevice.hasDeviceExtension(AMDAntiLag.VK_AMD_ANTI_LAG_EXTENSION_NAME)
				? VkPhysicalDeviceAntiLagFeaturesAMD.calloc(stack).sType$Default()
				: null;
			if (antiLagFeats != null) {
				antiLagFeats.pNext(feats2.pNext());
				feats2.pNext(antiLagFeats.address());
			}
			var maintenance = VulkanMailboxMonitor.queryFeature(stack, vkPhys, vendorId, deviceName, feats2,
				physicalDevice.hasDeviceExtension(VulkanMailboxMonitor.EXTENSION));
			VK12.vkGetPhysicalDeviceFeatures2(vkPhys, feats2);
			if (maintenance != null && maintenance.swapchainMaintenance1()) {
				extensions.add(VulkanMailboxMonitor.EXTENSION);
				features.add(VulkanFeatureDefs.SWAPCHAIN_MAINTENANCE);
			}

			if (cfg.backendVulkanModernGpu && vk12Feats.drawIndirectCount()) {
				features.add(DRAW_INDIRECT_COUNT_FEATURE);
				drawIndirectCount = true;
			}

			if (Win32DisplayRuntime.IS_WINDOWS && surfaceCapabilities2Enabled
				&& physicalDevice.hasDeviceExtension(EXTFullScreenExclusive.VK_EXT_FULL_SCREEN_EXCLUSIVE_EXTENSION_NAME)) {
				extensions.add(EXTFullScreenExclusive.VK_EXT_FULL_SCREEN_EXCLUSIVE_EXTENSION_NAME);
				fullScreenExclusive = true;
			}
			if (Win32DisplayRuntime.IS_WINDOWS && com.ephemera.core.pacing.DxgiOwnershipPolicy.vulkanAllowed(
				DXGI_MODE, vendorId, props.deviceType() == org.lwjgl.vulkan.VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU, deviceName)
				&& physicalDevice.hasDeviceExtension(KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME)) {
				// Avoid duplicating VK_KHR_external_memory_win32 when Minecraft 26.4+'s own DXGI path already requests it.
				if (!extensions.contains(KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME)) {
					extensions.add(KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME);
					extMemAdded = true;
				}
				extMemWin32 = true;
			}

			if (fifoLatestExt != null && fifoLatestFeats != null && fifoLatestFeats.presentModeFifoLatestReady()) {
				extensions.add(fifoLatestExt);
				features.add(FIFO_LATEST_READY_FEATURE);
				fifoLatestReady = true;
			}

			if (presentIdFeats != null && presentIdFeats.presentId() && vk12Feats.timelineSemaphore()) {
				extensions.add(KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME);
				extensions.add(NVLowLatency2.VK_NV_LOW_LATENCY_2_EXTENSION_NAME);
				features.add(PRESENT_ID_FEATURE);
				nvLowLatency = true;
			}

			if (antiLagFeats != null && antiLagFeats.antiLag()) {
				extensions.add(AMDAntiLag.VK_AMD_ANTI_LAG_EXTENSION_NAME);
				features.add(ANTI_LAG_FEATURE);
				amdAntiLag = true;
			}

			if (hasMeshExt && meshFeats != null && meshProps != null && meshFeats.meshShader()) {
				maxMeshVerts = meshProps.maxMeshOutputVertices();
				maxMeshPrims = meshProps.maxMeshOutputPrimitives();
				maxMeshWgX = workGroupLimit(meshProps.maxMeshWorkGroupCount(0), meshProps.maxMeshWorkGroupTotalCount());
				maxTaskWgX = workGroupLimit(meshProps.maxTaskWorkGroupCount(0), meshProps.maxTaskWorkGroupTotalCount());
				int maxInvoc = meshProps.maxMeshWorkGroupInvocations();
				int pref = meshProps.maxPreferredMeshWorkGroupInvocations();
				preferredMeshWg = pref > 0 ? Math.min(pref, maxInvoc) : Math.min(32, maxInvoc);

				// Our 32-quad terrain meshlets need 128 vertices, 64 triangles, and 32 invocations
				if (maxMeshVerts >= 128 && maxMeshPrims >= 64 && maxInvoc >= 32 && maxMeshWgX > 0) {
					extensions.add(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME);
					features.add(MESH_SHADER_FEATURE);
					meshEnabled = true;
					// Each task group can emit up to 128 mesh workgroups.
					if (meshFeats.taskShader() && maxTaskWgX > 0 && maxMeshWgX >= 128) {
						features.add(TASK_SHADER_FEATURE);
						taskEnabled = true;
					}
				} else {
					LOGGER.info("Skipping VK_EXT_mesh_shader on {}: insufficient limits (verts={}, prims={}, invoc={}, wgX={})",
						deviceName, maxMeshVerts, maxMeshPrims, maxInvoc, maxMeshWgX);
				}
			}
		} catch (Throwable t) {
			LOGGER.warn("Failed to probe modern Vulkan GPU extensions; continuing with standard Vulkan 1.2: {}", t.toString());
			extensions.remove(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME);
			extensions.remove(EXTFullScreenExclusive.VK_EXT_FULL_SCREEN_EXCLUSIVE_EXTENSION_NAME);
			if (extMemAdded) {
				extensions.remove(KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME);
				extMemAdded = false;
			}
			extensions.remove(KHRPresentModeFifoLatestReady.VK_KHR_PRESENT_MODE_FIFO_LATEST_READY_EXTENSION_NAME);
			extensions.remove(EXTPresentModeFifoLatestReady.VK_EXT_PRESENT_MODE_FIFO_LATEST_READY_EXTENSION_NAME);
			extensions.remove(KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME);
			extensions.remove(NVLowLatency2.VK_NV_LOW_LATENCY_2_EXTENSION_NAME);
			extensions.remove(AMDAntiLag.VK_AMD_ANTI_LAG_EXTENSION_NAME);
			features.remove(MESH_SHADER_FEATURE);
			features.remove(TASK_SHADER_FEATURE);
			features.remove(DRAW_INDIRECT_COUNT_FEATURE);
			features.remove(FIFO_LATEST_READY_FEATURE);
			features.remove(PRESENT_ID_FEATURE);
			features.remove(ANTI_LAG_FEATURE);
			extensions.remove(VulkanMailboxMonitor.EXTENSION);
			features.remove(VulkanFeatureDefs.SWAPCHAIN_MAINTENANCE);
			nvLowLatency = false;
			amdAntiLag = false;
			meshEnabled = false;
			taskEnabled = false;
			drawIndirectCount = false;
			fullScreenExclusive = false;
			extMemWin32 = false;
			fifoLatestReady = false;
			taskSubgroupBallot = false;
		}

		// The 26.3 Iris compatibility mixin is registered only on that line with Iris loaded.
		// Keep the Windows AMD queue on the original synchronous path after a watchdog reset
		// observed with this combination. Other drivers and later Iris adapters are unaffected.
		boolean irisAmd = Win32DisplayRuntime.IS_WINDOWS && vendorId == VENDOR_AMD
			&& com.ephemera.core.diagnostics.MixinHealth.isApplied("IrisPipelineLibraryMixin");
		Snapshot snap = new Snapshot(
			true, vendorId, deviceName, apiVersion,
			cfg.backendVulkanModernGpu && !irisAmd, checkpointsBypassed,
			meshEnabled, taskEnabled, drawIndirectCount, fullScreenExclusive, fifoLatestReady, nvLowLatency, amdAntiLag,
			subgroupBallot, taskSubgroupBallot,
			preferredMeshWg, maxMeshVerts, maxMeshPrims, maxMeshWgX, maxTaskWgX, maxComputeWgX, maxDrawIndirectCount
		);
		current = snap;
		externalMemoryWin32Enabled = extMemWin32;
		addedExternalMemoryWin32 = extMemAdded;
		swapchainMaintenance1Enabled = features.contains(VulkanFeatureDefs.SWAPCHAIN_MAINTENANCE);
		meshEngineActive = false;
		setPresentMode(PresentMode.UNKNOWN);

		LOGGER.info("Modern Vulkan GPU init [{} / {}]: modernSync={}, checkpointsBypassed={}({}), meshShader={} (task={}, prefWG={}, maxV={}, maxP={}), drawIndirectCount={}, fullScreenExclusive={}, extMemWin32={}, fifoLatestReady={}, nvLowLatency2={}, amdAntiLag={}, subgroups={}, taskBallot={}",
			snap.vendorLabel(), deviceName, snap.modernSyncEnabled(), snap.checkpointsBypassed(),
			bypassedCheckpointExt != null ? bypassedCheckpointExt : "none",
			meshEnabled, taskEnabled, preferredMeshWg, maxMeshVerts, maxMeshPrims,
			drawIndirectCount, fullScreenExclusive, extMemWin32, fifoLatestReady, nvLowLatency, amdAntiLag, subgroupBallot, taskSubgroupBallot);

		return new ProbeResult(meshEnabled, taskEnabled, drawIndirectCount, fullScreenExclusive, fifoLatestReady, nvLowLatency || amdAntiLag, features.contains(VulkanFeatureDefs.SWAPCHAIN_MAINTENANCE));
	}

	/** Called if vkCreateDevice fails and we retry without optional modern extensions. */
	public static void rollbackOptionalExtensions(Collection<String> extensions, Set<VulkanFeature> features) {
		extensions.remove(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME);
		extensions.remove(EXTFullScreenExclusive.VK_EXT_FULL_SCREEN_EXCLUSIVE_EXTENSION_NAME);
		if (addedExternalMemoryWin32) {
			extensions.remove(KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME);
			addedExternalMemoryWin32 = false;
		}
		extensions.remove(KHRPresentModeFifoLatestReady.VK_KHR_PRESENT_MODE_FIFO_LATEST_READY_EXTENSION_NAME);
		extensions.remove(EXTPresentModeFifoLatestReady.VK_EXT_PRESENT_MODE_FIFO_LATEST_READY_EXTENSION_NAME);
		extensions.remove(KHRPresentId.VK_KHR_PRESENT_ID_EXTENSION_NAME);
		extensions.remove(NVLowLatency2.VK_NV_LOW_LATENCY_2_EXTENSION_NAME);
		extensions.remove(AMDAntiLag.VK_AMD_ANTI_LAG_EXTENSION_NAME);
		features.remove(MESH_SHADER_FEATURE);
		features.remove(TASK_SHADER_FEATURE);
		features.remove(DRAW_INDIRECT_COUNT_FEATURE);
		features.remove(FIFO_LATEST_READY_FEATURE);
		features.remove(PRESENT_ID_FEATURE);
		features.remove(ANTI_LAG_FEATURE);
		extensions.remove(VulkanMailboxMonitor.EXTENSION);
		features.remove(VulkanFeatureDefs.SWAPCHAIN_MAINTENANCE);
		Snapshot old = current;
		current = new Snapshot(
			old.initialized(), old.vendorId(), old.deviceName(), old.apiVersion(),
			old.modernSyncEnabled(), old.checkpointsBypassed(),
			false, false, false, false, false, false, false, old.computeSubgroupBallot(), false,
			0, 0, 0, 0, 0, old.maxComputeWorkGroupCountX(), old.maxDrawIndirectCount()
		);
		meshEngineActive = false;
		externalMemoryWin32Enabled = false;
		swapchainMaintenance1Enabled = false;
		setPresentMode(PresentMode.UNKNOWN);
	}

	public record ProbeResult(boolean meshEnabled, boolean taskEnabled, boolean drawIndirectCount,
							  boolean fullScreenExclusive, boolean fifoLatestReady, boolean driverLowLatency, boolean maintenance) {
		public boolean anyAdded() {
			return meshEnabled || taskEnabled || drawIndirectCount || fullScreenExclusive || fifoLatestReady || driverLowLatency || maintenance;
		}
	}

	/** The atlas has linear mip filtering on this Vulkan path. Other GPUs keep explicit LOD blending. */
	public static boolean useLinearTerrainMips() {
		var gpu = current;
		return gpu.initialized() && useLinearTerrainMips(gpu.vendorId(), gpu.deviceName());
	}

	static boolean useLinearTerrainMips(int vendor, String name) {
		return vendor == VENDOR_NVIDIA && name != null && name.contains("RTX 4060 Laptop GPU");
	}

	public static boolean swapchainMaintenance1Enabled() {
		return swapchainMaintenance1Enabled;
	}
}
