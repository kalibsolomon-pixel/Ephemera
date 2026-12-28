package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.pacing.MailboxCadence;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTFullScreenExclusive;
import org.lwjgl.vulkan.KHRGetSurfaceCapabilities2;
import org.lwjgl.vulkan.KHRSwapchainMaintenance1;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceSurfaceInfo2KHR;
import org.lwjgl.vulkan.VkPhysicalDeviceSwapchainMaintenance1FeaturesKHR;
import org.lwjgl.vulkan.VkSurfaceCapabilities2KHR;
import org.lwjgl.vulkan.VkSurfaceFullScreenExclusiveInfoEXT;
import org.lwjgl.vulkan.VkSurfacePresentModeCompatibilityKHR;
import org.lwjgl.vulkan.VkSurfacePresentModeKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.lwjgl.vulkan.VkSwapchainPresentModesCreateInfoKHR;

import static org.lwjgl.vulkan.KHRSurface.VK_PRESENT_MODE_FIFO_KHR;
import static org.lwjgl.vulkan.KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR;
import static org.lwjgl.vulkan.KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR;

/** Render-thread state for a single Windows NVIDIA laptop swapchain. */
public final class VulkanMailboxMonitor {
	public static final String EXTENSION = KHRSwapchainMaintenance1.VK_KHR_SWAPCHAIN_MAINTENANCE_1_EXTENSION_NAME;
	private static final boolean AUTO = !"false".equalsIgnoreCase(System.getProperty("ephemera.vulkan.autoMailbox"));
	public static final boolean DYNAMIC = AUTO && !"false".equalsIgnoreCase(System.getProperty("ephemera.vulkan.dynamicMailbox"));

	public static boolean wantsSurfaceMaintenance1() {
		return DYNAMIC || VulkanNvDxgiHeartbeat.isRequested();
	}
	// Respect a player who turns Prefer Mailbox back on after recovery.
	private static boolean disabledOnce;
	private static boolean dynamicFailed;
	private final MailboxCadence cadence = new MailboxCadence();
	private int mode = -1;
	private boolean pending;

	public static boolean supported(boolean windows, int vendor, String deviceName, boolean exclusive,
									boolean tearFree, boolean immediate) {
		return laptop(windows, vendor, deviceName)
			&& !exclusive && !tearFree && immediate;
	}

	private static boolean laptop(boolean windows, int vendor, String deviceName) {
		return windows && vendor == VulkanModernCapabilities.VENDOR_NVIDIA && deviceName != null && deviceName.contains("Laptop GPU");
	}

	static VkPhysicalDeviceSwapchainMaintenance1FeaturesKHR queryFeature(MemoryStack stack, VkPhysicalDevice gpu,
			int vendor, String name, VkPhysicalDeviceFeatures2 features, boolean available) {
		boolean wanted = (DYNAMIC && laptop(Win32DisplayRuntime.IS_WINDOWS, vendor, name))
			|| (VulkanNvDxgiHeartbeat.isRequested() && Win32DisplayRuntime.IS_WINDOWS
				&& vendor == VulkanModernCapabilities.VENDOR_NVIDIA);
		if (!wanted || !available
				|| !gpu.getInstance().getCapabilities().VK_KHR_surface_maintenance1) return null;
		var maintenance = VkPhysicalDeviceSwapchainMaintenance1FeaturesKHR.calloc(stack).sType$Default()
			.pNext(features.pNext());
		features.pNext(maintenance.address());
		return maintenance;
	}

	/** -1 means the swapchain has a fixed mode. */
	public int mode() {
		return mode;
	}

	public void prepare(VkDevice device, VkSwapchainCreateInfoKHR create, MemoryStack stack, boolean disallowFse, int surfaceMinImages) {
		if (!DYNAMIC || dynamicFailed || disabledOnce || !device.getCapabilities().VK_KHR_swapchain_maintenance1) return;
		// NVIDIA can advertise both modes as compatible with FIFO but not with each other.
		// Check the actual surface and declare the complete set at creation. The first
		// present explicitly selects Mailbox, so no frame is displayed in FIFO.
		var gpu = device.getPhysicalDevice();
		var query = VkSurfacePresentModeKHR.calloc(stack).sType$Default().presentMode(VK_PRESENT_MODE_FIFO_KHR);
		var input = VkPhysicalDeviceSurfaceInfo2KHR.calloc(stack).sType$Default()
			.surface(create.surface()).pNext(query.address());
		if (disallowFse) {
			query.pNext(VkSurfaceFullScreenExclusiveInfoEXT.calloc(stack).sType$Default()
				.fullScreenExclusive(EXTFullScreenExclusive.VK_FULL_SCREEN_EXCLUSIVE_DISALLOWED_EXT).address());
		}
		var modes = stack.mallocInt(16);
		var compatible = VkSurfacePresentModeCompatibilityKHR.calloc(stack).sType$Default().pPresentModes(modes);
		var output = VkSurfaceCapabilities2KHR.calloc(stack).sType$Default().pNext(compatible.address());
		if (KHRGetSurfaceCapabilities2.vkGetPhysicalDeviceSurfaceCapabilities2KHR(gpu, input, output) != VK12.VK_SUCCESS) return;
		boolean immediate = false, mailbox = false, fifo = false;
		for (int i = 0; i < Math.min(compatible.presentModeCount(), modes.capacity()); i++) {
			fifo |= modes.get(i) == VK_PRESENT_MODE_FIFO_KHR;
			immediate |= modes.get(i) == VK_PRESENT_MODE_IMMEDIATE_KHR;
			mailbox |= modes.get(i) == VK_PRESENT_MODE_MAILBOX_KHR;
		}
		if (!fifo || !immediate || !mailbox || !fits(create, output, surfaceMinImages)) return;
		output.pNext(0L);
		query.presentMode(VK_PRESENT_MODE_MAILBOX_KHR);
		if (KHRGetSurfaceCapabilities2.vkGetPhysicalDeviceSurfaceCapabilities2KHR(gpu, input, output) != VK12.VK_SUCCESS
				|| !fits(create, output, surfaceMinImages)) return;
		query.presentMode(VK_PRESENT_MODE_IMMEDIATE_KHR);
		if (KHRGetSurfaceCapabilities2.vkGetPhysicalDeviceSurfaceCapabilities2KHR(gpu, input, output) != VK12.VK_SUCCESS
				|| !fits(create, output, surfaceMinImages)) return;
		var list = VkSwapchainPresentModesCreateInfoKHR.calloc(stack).sType$Default().pNext(create.pNext())
			.pPresentModes(stack.ints(VK_PRESENT_MODE_FIFO_KHR, VK_PRESENT_MODE_MAILBOX_KHR, VK_PRESENT_MODE_IMMEDIATE_KHR));
		create.presentMode(VK_PRESENT_MODE_FIFO_KHR).pNext(list.address());
		mode = VK_PRESENT_MODE_MAILBOX_KHR;
		VulkanModernCapabilities.LOGGER.info("Enabled dynamic Mailbox/Immediate presentation");
	}

	private static boolean fits(VkSwapchainCreateInfoKHR create, VkSurfaceCapabilities2KHR output, int surfaceMinImages) {
		var caps = output.surfaceCapabilities();
		int width = create.imageExtent().width(), height = create.imageExtent().height();
		// Deep acquire and DXGI handoff use the original surface minimum. Never
		// let a dynamic mode reduce the number of spare images they can count on.
		return caps.minImageCount() <= surfaceMinImages && create.minImageCount() >= caps.minImageCount()
			&& (caps.maxImageCount() == 0 || create.minImageCount() <= caps.maxImageCount())
			&& width >= caps.minImageExtent().width() && width <= caps.maxImageExtent().width()
			&& height >= caps.minImageExtent().height() && height <= caps.maxImageExtent().height()
			&& (create.imageUsage() & ~caps.supportedUsageFlags()) == 0;
	}

	public void useFixedMode() {
		dynamicFailed = true;
		mode = -1;
	}

	public void observe(long nowNs, boolean eligible) {
		if (!AUTO || (disabledOnce && !pending)) return;
		Minecraft mc = Minecraft.getInstance();
		var config = EphemeraCommon.config();
		if (!eligible || mc == null || mc.gui == null || !mc.isWindowActive()
				|| config.backendVulkanTearFreeUncapped || mc.gui.overlay() != null
				|| (mc.options.enableVsync().get() && !EphemeraPacerRuntime.auroraForcesVsyncOff())
				|| VulkanDxgiAsyncPresenter.ownsCurrentFrame() || EphemeraPacerRuntime.isUserGameplayFpsCapActive(mc)) {
			cadence.reset();
			return;
		}
		var screen = mc.gui.screen();
		if (pending) {
			if (config.backendVulkanMailboxUncapped) {
				pending = false;
			} else if (screen instanceof PauseScreen || screen instanceof TitleScreen) {
				pending = false;
				RenderPlatform.invalidateSurfaceConfiguration(mc);
			}
			return;
		}
		int hz = config.backendVulkanMailboxUncapped && mc.level != null && screen == null
				&& !mc.isPaused() && EphemeraPacerRuntime.isUncappedThroughputFrame()
			? EphemeraPacerRuntime.detectedRefreshRate(mc) : 0;
		if (cadence.observe(nowNs, hz)) {
			disabledOnce = true;
			config.disableMailboxForSession();
			pending = mode < 0;
			if (!pending) {
				mode = VK_PRESENT_MODE_IMMEDIATE_KHR;
				VulkanModernCapabilities.setPresentMode(VulkanModernCapabilities.PresentMode.IMMEDIATE, true);
			}
			VulkanModernCapabilities.LOGGER.info("Disabled Prefer Mailbox after uneven frames at twice {} Hz, dynamic={}", hz, !pending);
		}
	}
}
