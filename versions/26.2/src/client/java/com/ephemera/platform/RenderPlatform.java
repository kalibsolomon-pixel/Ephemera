package com.ephemera.platform;

import com.ephemera.EphemeraClient;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.mixin.client.culling.EntityRendererAccessor;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.backend.VulkanDxgiAsyncPresenter;
import com.ephemera.render.backend.GlRenderPassPool;
import com.ephemera.render.backend.VulkanAsyncPresenter;
import com.ephemera.render.backend.VulkanDescriptorPlan;
import com.ephemera.render.backend.VulkanLowLatencyRuntime;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.ephemera.render.culling.FastShadowCache;
import com.ephemera.render.fastwrite.FastCuboidWriter;
import com.ephemera.render.fastwrite.FastGlyphWriter;
import com.ephemera.render.fastwrite.FastLineWriter;
import com.ephemera.render.fastwrite.FastQuadWriter;
import com.ephemera.render.fastwrite.FrameSubmitMatrixPool;
import com.ephemera.render.gui.GuiItemBakingManager;
import com.ephemera.render.gui.TextureSetupCache;
import com.ephemera.render.gui.WorldPreparedTextCache;
import com.ephemera.render.instancing.InstancedGpu;
import com.ephemera.render.terrain.ChunkRenderBatcher;
import com.ephemera.render.terrain.vulkan.VulkanMeshTerrainEngine;
import com.ephemera.visuals.AnisotropyService;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.Monitor;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.system.MemoryStack;

/**
 * Minecraft 26.2 side of the version seam: everything shared code needs from the Blaze3D GPU
 * layer, the window, or the 26.2-only render features. Each supported version ships its own
 * {@code RenderPlatform} with the same static signatures.
 */
public final class RenderPlatform {
	// Limit automatic recovery to the 26.2 GLFW playtest until the legacy input paths are validated.
	static final boolean DXGI_POLL_RECOVERY = true;
	// Sample ownership at poll time. A startup request alone cannot distinguish WSI fallback.
	static boolean dxgiOwnsPoll() {
		return GlDxgiAsyncPresenter.ownsCurrentFrame() || VulkanDxgiAsyncPresenter.ownsCurrentFrame();
	}
	private static final java.util.function.Supplier<String> CLEAR_ITEM_ROW_LABEL = () -> "Clear GUI item row";
	private static final Optional<org.joml.Vector4fc> CLEAR_COLOR_OPT = Optional.of(GuiRenderer.CLEAR_COLOR);
	private static final OptionalDouble CLEAR_DEPTH_ZERO = OptionalDouble.of(0.0);

	private RenderPlatform() {}

	/** Use the atlas's existing views and restrict Vulkan's attachment clears to the updated slots. */
	public static boolean clearItemRow(GpuTextureView color, GpuTextureView depth, int x, int y, int width, int height) {
		if (!(color instanceof VulkanGpuTextureView) || !(depth instanceof VulkanGpuTextureView)) return false;
		var pass = RenderPassDescriptor.create(CLEAR_ITEM_ROW_LABEL)
			.withColorAttachment(color, CLEAR_COLOR_OPT)
			.withDepthAttachment(depth, CLEAR_DEPTH_ZERO)
			.withRenderArea(new RenderPass.RenderArea(x, y, width, height));
		RenderSystem.getDevice().createCommandEncoder().createRenderPass(pass).close();
		return true;
	}

	/** Leaving a world: drop GPU-side caches tied to its render data. */
	public static void onWorldUnload() {
		PollingRateService.onLifecycleTransition();
		TextureSetupCache.clear();
		GlRenderPassPool.clearTextureCache();
		if (RenderSystem.isOnRenderThread()) {
			GlDxgiAsyncPresenter.invalidateSourceBinding();
			FastQuadWriter.clearItemRunCache();
		}
		ChunkRenderBatcher.get().release();
		InstancedGpu.onWorldUnload();
	}

	/** Resource reload finished: textures and samplers were recreated. */
	public static void onResourceReloadComplete() {
		TextureSetupCache.clear();
		GlRenderPassPool.clearTextureCache();
		if (RenderSystem.isOnRenderThread()) {
			GlDxgiAsyncPresenter.invalidateSourceBinding();
			VulkanDescriptorPlan.clearRenderThreadCache();
			FastQuadWriter.clearItemRunCache();
		}
		AnisotropyService.clearCache();
		if (!net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("sodium")) VulkanMeshTerrainEngine.get().prewarm();
	}

	public static void refreshBlockAtlasAnisotropy() {
		AnisotropyService.refreshBlockAtlas();
	}

	public static boolean isVulkanMeshShaderActive() {
		try {
			return VulkanMeshTerrainEngine.get().isAvailable();
		} catch (Throwable ignored) {
			return false;
		}
	}

	public static String meshShaderLabel() {
		return VulkanMeshTerrainEngine.get().usesTaskShader() ? "VK_EXT_mesh_shader (Task+Mesh)" : "VK_EXT_mesh_shader";
	}

	public static boolean awaitVulkanAcquireReady() {
		return VulkanAsyncPresenter.awaitAcquireReady();
	}

	/**
	 * Pre-input non-fatal backpressure wait for Vulkan DXGI Flip-Model presentation.
	 * OpenGL blits after {@code GameRenderer.render()} so waiting before input would serialize CPU
	 * rendering against DXGI without reducing mouse-to-render staleness.
	 */
	public static long awaitDxgiSlotBeforeInput(boolean uncappedGameplay) {
		if (VulkanDxgiAsyncPresenter.isActive()) {
			return VulkanDxgiAsyncPresenter.awaitNextSlotBeforeInput(uncappedGameplay);
		}
		return 0L;
	}

	public static boolean isVulkanAsyncPresentActive() {
		return VulkanAsyncPresenter.isActive();
	}

	/** Pre-wakes the async Vulkan present worker so it is warm when Stage 2 hands off {@code present()}. */
	public static void holdVulkanPresentSpinUntil(long deadlineNs) {
		VulkanAsyncPresenter.holdSpinUntil(deadlineNs);
	}

	/** Runs pre-input Vulkan low-latency sync (Reflex / Ultra); returns true if the render thread waited. */
	public static boolean awaitVulkanLowLatencyPreFrame(boolean nextFrameIsTick, boolean uncappedGameplay) {
		return VulkanLowLatencyRuntime.awaitPreFrame(nextFrameIsTick, uncappedGameplay);
	}

	/** Instead of the above when the frame is capped. */
	public static void skipVulkanLowLatencyPreFrame() {
		VulkanLowLatencyRuntime.skipPreFrame();
	}

	/** True when driver-native NVIDIA Reflex ({@code VK_NV_low_latency2}) paces frames instead of Ephemera's emulation. */
	public static boolean isVulkanNativeLowLatencyActive() {
		return VulkanLowLatencyRuntime.nativeActive();
	}

	/** Hardware-measured Vulkan GPU frame busy EMA in nanoseconds, or 0 when unavailable. */
	public static long vulkanEstimatedGpuBusyNs() {
		return VulkanLowLatencyRuntime.controller().estimatedGpuBusyNs();
	}

	public static boolean hasVulkanEncoder() {
		return VulkanLowLatencyRuntime.hasEncoder();
	}

	/** Diagnostics label for the active Vulkan low-latency path (native NVIDIA Reflex or Ephemera's emulation). */
	public static String vulkanLowLatencyLabel(EphemeraConfig.VulkanLowLatencyMode mode) {
		return VulkanLowLatencyRuntime.statusLabel(mode);
	}

	/** True when the active Vulkan swapchain uses VBlank-paced {@code VK_PRESENT_MODE_FIFO_LATEST_READY_KHR}. */
	public static boolean isVulkanFifoLatestReadyActive() {
		return com.ephemera.render.backend.VulkanModernCapabilities.isFifoLatestReadyActive();
	}

	/** Requests swapchain/surface reconfiguration when presentation mode settings change live. */
	public static void invalidateSurfaceConfiguration(Minecraft mc) {
		if (mc != null && mc.windowSurface() != null) {
			mc.invalidateSurfaceConfiguration();
		}
	}

	/** Resolves the native Win32 HWND for a GLFW window handle, or 0 outside Windows. */
	public static long nativeWindowHandle(long window) {
		return Win32DisplayRuntime.IS_WINDOWS && window != 0L ? GLFWNativeWin32.glfwGetWin32Window(window) : 0L;
	}

	/** Ephemera's buffered raw mouse reader is Win32-only ({@code GetRawInputBuffer}). */
	public static boolean supportsRawMouseInput() {
		return Win32DisplayRuntime.IS_WINDOWS;
	}

	/** Whether vanilla raw mouse input is enabled (GLFW on 26.2; SDL3 manages this natively on 26.3). */
	public static boolean isRawMouseInputEnabled(Minecraft mc) {
		return mc != null && mc.options != null && mc.options.rawMouseInput().get();
	}

	/** Re-applies vanilla raw mouse input registration on the active window. */
	public static void updateRawMouseInput(Minecraft mc, boolean enabled) {
		if (mc != null && mc.getWindow() != null) {
			mc.getWindow().updateRawMouseInput(enabled);
		}
	}

	/** Reads the optional {@code renderArea} from a {@code RenderPassDescriptor} (field on 26.2, getter on 26.3). */
	public static RenderPass.RenderArea renderArea(RenderPassDescriptor descriptor) {
		return descriptor.renderArea;
	}

	public static boolean canDeferMouse(Minecraft mc, EphemeraConfig cfg) {
		return cfg.windowsBufferedRawMouseInput && Win32BufferedRawMouse.isActive();
	}

	/** The dedicated reader keeps collecting motion during acquisition. */
	public static void refreshLateMouse(Minecraft mc) {}

	/** Re-polls OS input events immediately before camera movement on the render thread. */
	public static void pollInputEvents(Minecraft mc) {
		RenderSystem.pollEvents();
	}

	/** Backend name of the live device, or null before the device exists. */
	public static String deviceBackendName() {
		GpuDevice device = RenderSystem.tryGetDevice();
		return device != null ? device.getDeviceInfo().backendName() : null;
	}

	/** Adds the active terrain engine to a backend name for diagnostics. */
	public static String decorateBackendName(String backend) {
		if (VulkanModernCapabilities.isMeshEngineActive() && "Vulkan".equals(backend)) {
			return VulkanModernCapabilities.get().taskShaderEnabled() ? "Vulkan • Task+Mesh" : "Vulkan • Mesh";
		}
		return backend;
	}

	/** True when the game window is minimized (uses 26.2's {@code Window.isMinimized()} flag). */
	public static boolean isWindowMinimized(Minecraft mc) {
		Window win = mc != null ? mc.getWindow() : null;
		return win != null && (win.isMinimized() || win.getWidth() == 0 || win.getHeight() == 0);
	}

	/**
	 * Refresh rate of the monitor the window actually lives on ({@code Window.getRefreshRate()}
	 * only queries the primary display in windowed/borderless mode, which can under-report a
	 * 144/240 Hz secondary). Returns 0 when unknown.
	 */
	public static int refreshRate(Minecraft mc) {
		Window win = mc.getWindow();
		if (win == null) {
			return 0;
		}
		// The primary display wins ties when it contains the entire window. Avoid
		// scanning and formatting every monitor on each refresh-rate poll.
		if (Win32DisplayRuntime.IS_WINDOWS && RenderSystem.isOnRenderThread() && win.handle() != 0L
				&& GLFW.glfwGetWindowMonitor(win.handle()) == 0L) {
			long primary = GLFW.glfwGetPrimaryMonitor();
			GLFWVidMode mode = primary == 0L ? null : GLFW.glfwGetVideoMode(primary);
			if (mode != null && mode.refreshRate() > 0) {
				try (MemoryStack stack = MemoryStack.stackPush()) {
					var x = stack.mallocInt(1);
					var y = stack.mallocInt(1);
					GLFW.glfwGetMonitorPos(primary, x, y);
					if (Win32DisplayRuntime.containsWindow(x.get(0), y.get(0), mode.width(), mode.height(),
							win.getX(), win.getY(), win.getScreenWidth(), win.getScreenHeight())) {
						return mode.refreshRate();
					}
				}
			}
		}
		Monitor monitor = win.findBestMonitor();
		if (monitor != null) {
			long handle = monitor.monitor();
			if (handle != 0L && RenderSystem.isOnRenderThread()) {
				GLFWVidMode live = GLFW.glfwGetVideoMode(handle);
				if (live != null && live.refreshRate() > 0) {
					return live.refreshRate();
				}
			}
			int monitorHz = monitor.currentMode().getRefreshRate();
			if (monitorHz > 0) {
				return monitorHz;
			}
		}
		return win.getRefreshRate();
	}

	/** Aurora {@code ephemera:fast_write} ObjectShare handles; empty when unavailable on this version. */
	public static Map<String, MethodHandle> fastWriteHandles() {
		try {
			MethodHandles.Lookup lookup = MethodHandles.publicLookup();
			MethodHandle sdfGlyph = lookup.findStatic(FastGlyphWriter.class, "writeSdfGlyph",
				MethodType.methodType(boolean.class,
					VertexConsumer.class, Matrix4fc.class, int.class,
					float.class, float.class, float.class, float.class, float.class, float.class,
					float.class, float.class, int.class, int.class, boolean.class, boolean.class,
					float.class, float.class, float.class, float.class));
			MethodHandle sdfBox = lookup.findStatic(FastLineWriter.class, "writeSdfBox",
				MethodType.methodType(boolean.class,
					VertexConsumer.class, Matrix4f.class, Vec3.class,
					double.class, double.class, double.class, double.class, double.class, double.class,
					float.class, float.class, float.class, float.class, float.class));
			MethodHandle line = lookup.findStatic(FastLineWriter.class, "writeLine",
				MethodType.methodType(boolean.class,
					VertexConsumer.class, Matrix4f.class, Vec3.class,
					double.class, double.class, double.class, double.class, double.class, double.class,
					float.class, float.class, float.class, float.class, float.class, boolean.class));
			return Map.of("sdfGlyph", sdfGlyph, "sdfBox", sdfBox, "line", line);
		} catch (Throwable t) {
			EphemeraClient.LOGGER.warn("Could not publish Ephemera fast_write ObjectShare handles: {}", t.toString());
			return Map.of();
		}
	}

	/** The renderer's culling box for {@code entity} at its current position. */
	public static AABB cullingBox(EntityRenderer<?, ?> renderer, Entity entity) {
		return ((EntityRendererAccessor) renderer).ephemera$cullingBox(entity);
	}

	/** Standard (non-multidraw) terrain pipeline for {@code layer}. */
	public static RenderPipeline terrainPipeline(ChunkSectionLayer layer) {
		return layer.pipeline();
	}

	/** False on 26.2: {@code Globals} UBO places {@code GlintAlpha}/{@code GameTime} after {@code ScreenSize}. */
	public static boolean packedGlobalsUbo() {
		return false;
	}

	/** Shows a folder in the file manager. */
	public static void openFolder(java.nio.file.Path folder) {
		net.minecraft.util.Util.getPlatform().openPath(folder);
	}

	/** The per-frame caches of this version's renderer. */
	public static void onFrameHead() {
		if (GlDxgiAsyncPresenter.isActive()) {
			GlDxgiAsyncPresenter.pollReadyFrames();
		} else if (VulkanDxgiAsyncPresenter.isActive() || VulkanDxgiAsyncPresenter.hasRetiredImports()) {
			VulkanDxgiAsyncPresenter.pollReadyFrames();
		}
		GuiItemBakingManager.beginFrame();
		WorldPreparedTextCache.beginFrame();
		FastCuboidWriter.beginFrame();
		FrameSubmitMatrixPool.resetFrame();
	}

	public static void onRenderFrameEnd() {
		if (GlDxgiAsyncPresenter.isActive()) {
			GlDxgiAsyncPresenter.pollReadyFrames();
		} else if (VulkanDxgiAsyncPresenter.isActive() || VulkanDxgiAsyncPresenter.hasRetiredImports()) {
			VulkanDxgiAsyncPresenter.pollReadyFrames();
		}
		FrameSubmitMatrixPool.resetFrame();
	}

	/** Another world, or none. */
	public static void onLevelReset() {
		PollingRateService.onLifecycleTransition();
		if (RenderSystem.isOnRenderThread()) {
			GlDxgiAsyncPresenter.invalidateSourceBinding();
			FastQuadWriter.clearItemRunCache();
		}
		FastShadowCache.invalidate();
		WorldPreparedTextCache.invalidate();
	}

	/** Displays a non-intrusive system toast notification on the client. */
	public static void showSystemToast(
		Minecraft mc,
		net.minecraft.client.gui.components.toasts.SystemToast.SystemToastId id,
		net.minecraft.network.chat.Component title,
		net.minecraft.network.chat.Component body
	) {
		if (mc != null && mc.gui != null && mc.gui.toastManager() != null) {
			net.minecraft.client.gui.components.toasts.SystemToast.add(mc.gui.toastManager(), id, title, body);
		}
	}

	/** True when the Windows GLFW bounded non-WM_MOUSEMOVE poll pump is enabled on this version. */
	public static boolean isBoundedWin32PollActive() {
		return Win32BoundedPump.isEnabled();
	}

	/** Runs the bounded Win32 poll pump when supported on this version. */
	public static boolean tryBoundedWin32Poll(com.ephemera.core.platform.BoundedPumpPolicy.PollMetrics metrics) {
		return Win32BoundedPump.tryPoll(metrics);
	}

	/** Forces the next OS event poll to run vanilla {@code glfwPollEvents()}. */
	public static void forceVanillaNextPoll() {
		Win32BoundedPump.forceVanillaNextPoll();
	}

	/** Clears the one-shot vanilla poll flag after vanilla {@code glfwPollEvents()} finishes. */
	public static void clearForceVanillaNextPoll() {
		Win32BoundedPump.clearForceVanillaNextPoll();
	}

	/** Effective mouse resampling status for GLFW-based 26.2 (requires buffered raw mouse input). */
	public static String mouseResamplingState(boolean bufferedActive) {
		if (!com.ephemera.EphemeraCommon.config().windowsMouseResampling) {
			return "off";
		}
		return bufferedActive ? "active" : "inactive(buffered=false)";
	}

	/** True when Ephemera's Win32 off-thread raw mouse worker currently owns mouse input delivery. */
	public static boolean ownsBufferedRawMouse(Minecraft mc, EphemeraConfig cfg) {
		return cfg != null
			&& cfg.windowsBufferedRawMouseInput
			&& Win32BufferedRawMouse.isSupported()
			&& isRawMouseInputEnabled(mc)
			&& (Win32BufferedRawMouse.isActive() || Win32BufferedRawMouse.isRequested());
	}

	/** SDL3 resampling does not apply to GLFW-based 26.2 builds. */
	public static boolean ownsSdlMouseResampling(EphemeraConfig cfg) {
		return false;
	}
}
