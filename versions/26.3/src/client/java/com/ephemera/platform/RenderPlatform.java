package com.ephemera.platform;

import com.ephemera.EphemeraClient;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.mixin.client.culling.EntityRendererAccessor;
import com.ephemera.mixin.client.engine.MinecraftSdlEventHandlerAccessor;
import com.ephemera.mixin.client.engine.SdlMouseMotionInvoker;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.backend.RenderThreadTextureBindings;
import com.ephemera.render.backend.VulkanAsyncPresenter;
import com.ephemera.render.backend.VulkanDescriptorPlan;
import com.ephemera.render.backend.VulkanDxgiAsyncPresenter;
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
import com.ephemera.visuals.ShaderPatchService;
import com.mojang.blaze3d.platform.Monitor;
import com.mojang.blaze3d.platform.VideoMode;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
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
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;

/**
 * Minecraft 26.3 side of the version seam (RenderPearl GPU layer, SDL3 window, native
 * {@code MULTIDRAW_TERRAIN}, and full Ephemera terrain + Vulkan Task+Mesh engine).
 */
public final class RenderPlatform {
	private static final java.util.function.Supplier<String> CLEAR_ITEM_ROW_LABEL = () -> "Clear GUI item row";
	private static final Optional<org.joml.Vector4fc> CLEAR_COLOR_OPT = Optional.of(GuiRenderer.CLEAR_COLOR);
	private static final OptionalDouble CLEAR_DEPTH_ZERO = OptionalDouble.of(0.0);

	private RenderPlatform() {}

	/** Use the atlas's existing views and restrict Vulkan's attachment clears to the updated slots. */
	public static boolean clearItemRow(GpuTextureView color, GpuTextureView depth, int x, int y, int width, int height) {
		if (!(color instanceof VulkanGpuTextureView) || !(depth instanceof VulkanGpuTextureView)) return false;
		var pass = RenderPassDescriptor.builder(CLEAR_ITEM_ROW_LABEL)
			.withColorAttachment(color, CLEAR_COLOR_OPT)
			.withDepthAttachment(depth, CLEAR_DEPTH_ZERO)
			.withRenderArea(new RenderPass.RenderArea(x, y, width, height)).build();
		RenderSystem.getDevice().createCommandEncoder().createRenderPass(pass).close();
		return true;
	}

	/** Leaving a world: drop GPU-side caches tied to its render data. */
	public static void onWorldUnload() {
		TextureSetupCache.clear();
		RenderThreadTextureBindings.INSTANCE.clear();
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
		RenderThreadTextureBindings.INSTANCE.clear();
		if (RenderSystem.isOnRenderThread()) {
			GlDxgiAsyncPresenter.invalidateSourceBinding();
			VulkanDescriptorPlan.clearRenderThreadCache();
			FastQuadWriter.clearItemRunCache();
		}
		AnisotropyService.clearCache();
		ShaderPatchService.clearTextCache();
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

	/** Resolves the native Win32 HWND for an SDL3 window handle, or 0 outside Windows. */
	public static long nativeWindowHandle(long window) {
		if (!Win32DisplayRuntime.IS_WINDOWS || window == 0L) {
			return 0L;
		}
		int props = SDLVideo.SDL_GetWindowProperties(window);
		return props == 0 ? 0L : SDLProperties.SDL_GetPointerProperty(props, SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0L);
	}

	public static boolean supportsRawMouseInput() {
		return false;
	}

	/** SDL3 manages raw mouse input natively on 26.3. */
	public static boolean isRawMouseInputEnabled(Minecraft mc) {
		return false;
	}

	/** No-op on 26.3 where SDL3 manages raw mouse input natively. */
	public static void updateRawMouseInput(Minecraft mc, boolean enabled) {}

	/** Reads the optional {@code renderArea} from a {@code RenderPassDescriptor} (field on 26.2, getter on 26.3). */
	public static RenderPass.RenderArea renderArea(RenderPassDescriptor descriptor) {
		return descriptor.renderArea();
	}

	public static boolean canDeferMouse(Minecraft mc, EphemeraConfig cfg) {
		return Win32BufferedRawMouse.isSupported()
			&& (Object) mc instanceof MinecraftSdlEventHandlerAccessor acc
			&& (Object) acc.ephemera$sdlEventHandler() instanceof SdlMouseMotionInvoker;
	}

	public static void refreshLateMouse(Minecraft mc) {
		// Poll at the same point on every eligible frame. A work-duration threshold
		// can pick up new movement only on tick frames and cause a 20 Hz judder.
		if ((Object) mc instanceof MinecraftSdlEventHandlerAccessor acc
				&& (Object) acc.ephemera$sdlEventHandler() instanceof SdlMouseMotionInvoker handler) {
			SdlLateMouse.poll(handler);
		}
	}

	/** Re-polls OS input events immediately before camera movement on the render thread. */
	public static void pollInputEvents(Minecraft mc) {
		if ((Object) mc instanceof MinecraftSdlEventHandlerAccessor acc) {
			RenderSystem.pollEvents(acc.ephemera$sdlEventHandler());
		}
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

	/** True when the game window is minimized (zero framebuffer dimensions on 26.3). */
	public static boolean isWindowMinimized(Minecraft mc) {
		Window win = mc != null ? mc.getWindow() : null;
		return win != null && (win.isIconified() || win.getWidth() == 0 || win.getHeight() == 0);
	}

	/**
	 * Refresh rate of the monitor the window lives on, rounded; falls back to the window's active
	 * SDL display mode (as 26.2 falls back to {@code Window.getRefreshRate()}). 0 when unknown.
	 */
	public static int refreshRate(Minecraft mc) {
		Window win = mc.getWindow();
		if (win == null) {
			return 0;
		}
		Monitor monitor = win.findBestMonitor();
		if (monitor != null) {
			int monitorHz = Math.round(monitor.currentMode().getRefreshRate());
			if (monitorHz > 0) {
				return monitorHz;
			}
		}
		if (!RenderSystem.isOnRenderThread()) {
			return 0;
		}
		VideoMode active = win.getActiveVideoMode();
		return active != null ? Math.round(active.getRefreshRate()) : 0;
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

	/** The renderer's culling box for {@code entity} at its current position (zero-alloc for standard/living renderers). */
	public static AABB cullingBox(EntityRenderer<?, ?> renderer, Entity entity) {
		byte kind = EntityCullingBoxClassifier.kindOf(renderer.getClass());
		if (kind == EntityCullingBoxClassifier.BOX_STANDARD) {
			return entity.getBoundingBox();
		}
		if (kind == EntityCullingBoxClassifier.BOX_LIVING
				&& (!(entity instanceof LivingEntity living)
					|| !living.getItemBySlot(EquipmentSlot.HEAD).is(Items.DRAGON_HEAD))) {
			return entity.getBoundingBox();
		}
		// Partial tick 1 is the current box, matching 26.2 (callers add the xOld motion themselves).
		return ((EntityRendererAccessor) renderer).ephemera$cullingBox(entity, 1.0f);
	}

	/** Standard (non-multidraw) terrain pipeline for {@code layer}. */
	public static RenderPipeline terrainPipeline(ChunkSectionLayer layer) {
		return layer.pipeline(false);
	}

	/** True on 26.3: {@code Globals} UBO packs {@code GlintAlpha}/{@code GameTime} into the vec3 tail pads. */
	public static boolean packedGlobalsUbo() {
		return true;
	}

	/** Shows a folder in the file manager. */
	public static void openFolder(java.nio.file.Path folder) {
		com.mojang.blaze3d.Blaze3D.openPath(folder);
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

	/** SDL3 handles its own event pump on 26.3+. */
	public static boolean isBoundedWin32PollActive() {
		return false;
	}

	/** No-op on SDL3 builds. */
	public static boolean tryBoundedWin32Poll(com.ephemera.core.platform.BoundedPumpPolicy.PollMetrics metrics) {
		return false;
	}

	/** No-op on SDL3 builds. */
	public static void forceVanillaNextPoll() {}

	/** No-op on SDL3 builds. */
	public static void clearForceVanillaNextPoll() {}

	/** Effective mouse resampling status on SDL3 builds (SDL resamples independently of Win32 buffered input). */
	public static String mouseResamplingState(boolean bufferedActive) {
		return SdlMouseInput.resamplingStateLabel();
	}

	/** Win32 off-thread GLFW raw mouse input does not apply to SDL3 builds. */
	public static boolean ownsBufferedRawMouse(Minecraft mc, EphemeraConfig cfg) {
		return false;
	}

	/** True when Ephemera's SDL3 mouse resampling hook is actively applied and enabled on this platform. */
	public static boolean ownsSdlMouseResampling(EphemeraConfig cfg) {
		return cfg != null
			&& cfg.windowsMouseResampling
			&& Win32BufferedRawMouse.isSupported()
			&& com.ephemera.core.diagnostics.MixinHealth.isApplied("SdlMouseInputMixin");
	}
}
