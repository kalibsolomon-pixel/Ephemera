package com.ephemera.render.terrain.vulkan;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.memory.MemoryPressurePolicy;
import com.ephemera.core.terrain.BakedSectionMeshlets;
import com.ephemera.core.terrain.VulkanFrustumMath;
import com.ephemera.core.terrain.VulkanMeshPipelinePolicy;
import com.ephemera.core.visuals.ShaderSourcePatcher;
import com.ephemera.mixin.client.backend.CommandEncoderBackendAccessor;
import com.ephemera.mixin.client.backend.RenderPassBackendAccessor;
import com.ephemera.render.backend.VulkanEncoderBridge;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.ephemera.render.backend.VulkanPipelineCacheStore;
import com.ephemera.render.backend.VulkanRenderPassBridge;
import com.ephemera.render.terrain.SectionLayout;
import com.ephemera.visuals.HeldWorldLightTracker;
import com.ephemera.visuals.VisualsRuntime;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanConst;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuBuffer;
import com.mojang.blaze3d.vulkan.VulkanGpuSampler;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfoKHR;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Nvidium-class cross-vendor {@code VK_EXT_mesh_shader} terrain renderer for modern AMD
 * (RDNA 2/3/4 — RX 9070 XT) and NVIDIA (RTX 20/30/40/50) GPUs on Minecraft 26.2's native Vulkan
 * Blaze3D backend.
 *
 * <p>On GPUs supporting hardware Task + Mesh shaders (RX 9070 XT, RTX 20/30/40/50), runs a pure
 * single-pass {@code Task + Mesh} graphics pipeline with ReBAR host-visible ring buffers:
 * zero compute pass, zero compute-to-graphics barrier, zero {@code visibleMeshlets} VRAM traffic,
 * zero texture fetches in the Mesh Shader stage, and ONE single {@code vkCmdDrawMeshTasksEXT}
 * per opaque layer (sharing ONE push-descriptor set across SOLID and CUTOUT).
 */
public final class VulkanMeshTerrainEngine {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VulkanMesh");
	private static final VulkanMeshTerrainEngine INSTANCE = new VulkanMeshTerrainEngine();

	private static final int[] INITIAL_INDIRECT_WORDS = {0, 1, 1, 0, 1, 1};

	private @Nullable VulkanDevice device;
	private volatile @Nullable VulkanMeshArena arena;
	private @Nullable GpuDevice frameDevice;
	private @Nullable VulkanEncoderBridge frameBridge;
	private int taskGroupLimit;
	private int computeGroupLimit;
	private int computeMeshletLimit;
	private boolean taskShaderMode;
	private boolean taskBallotMode;

	// Compute cull pipeline (fallback only when !taskShaderMode)
	private long computeSetLayout;
	private long computePipelineLayout;
	private long computePipeline;

	// Task + Mesh + Fragment graphics pipelines (SOLID = 0, CUTOUT = 1)
	private long meshSetLayout;
	private long meshPipelineLayout;
	private long taskShaderModule;
	private long meshShaderModule;
	private long heldLightMeshShaderModule;
	private final VulkanMeshPipelinePolicy pipelinePolicy = new VulkanMeshPipelinePolicy();
	// Primitive copy of the compiled ShaderSourcePatcher.Options (zero-alloc per-frame check)
	private int compiledColorFormat;
	private int compiledDepthFormat;
	private boolean compiledVisualValid;
	private int compiledVisualGateVersion = Integer.MIN_VALUE;
	private boolean compiledSmoothFog;
	private boolean compiledDither;
	private boolean compiledHorizon;
	private boolean compiledHeldWorldLight;
	private float compiledDitherStrength;
	private long pipelineCache;

	// Off-heap push-descriptor + push-constant template (allocated once per device):
	// 12 VkWriteDescriptorSet | 10 VkDescriptorBufferInfo | 2 VkDescriptorImageInfo | 8-byte push constants
	private static final int MESH_WRITES = 12;
	private static final int MESH_BUF_INFOS = 10;
	private static final int MESH_IMG_INFOS = 2;
	private long meshWritesAddr;
	private long meshBufInfosAddr;
	private long meshImgInfosAddr;
	private long pushConstAddr;

	// Reusable per-frame scratch (zero GC)
	private final Matrix4f clipMatrix = new Matrix4f();
	private final Matrix4f frameModelView = new Matrix4f();
	private final Matrix4f mvpMatrix = new Matrix4f();
	private final float[] clipFloats = new float[16];
	private final float[] frustumPlanes = new float[VulkanFrustumMath.PLANE_FLOATS];
	private final ByteBuffer indirectResetBuf = ByteBuffer.allocateDirect(VulkanMeshArena.INDIRECT_CMD_BYTES).order(ByteOrder.nativeOrder());

	private int frameSolidTasks;
	private int frameCutoutTasks;
	private int frameActiveLayerMask;
	private volatile boolean failed;

	private VulkanMeshTerrainEngine() {}

	public static VulkanMeshTerrainEngine get() {
		return INSTANCE;
	}

	/** True when {@code VK_EXT_mesh_shader} is enabled, ready, and no external shaders are active. */
	public boolean isAvailable() {
		GpuDevice gpu = RenderSystem.tryGetDevice();
		return gpu != null && "Vulkan".equals(gpu.getDeviceInfo().backendName())
			&& isMeshBakingEligible() && !VisualsRuntime.externalShadersActive();
	}

	/** Worker-safe meshlet bake gate, backed by the volatile failure and device capability state. */
	public boolean isMeshBakingEligible() {
		return !failed && VulkanModernCapabilities.meshShaderSupportedAndEnabled();
	}

	/**
	 * True once the engine has permanently failed and fallen back. Cheaper than
	 * {@link #isAvailable()} for mid-loop bail-outs: availability can only drop while iterating
	 * visible sections when {@code uploadSection} fails inside the engine.
	 */
	public boolean isFailed() {
		return failed;
	}

	public boolean usesTaskShader() {
		return taskShaderMode;
	}

	/**
	 * Eagerly compiles Task/Mesh/Fragment shaders and SOLID+CUTOUT graphics pipelines outside the
	 * active render pass (called on resource reload / world entry) to avoid first-draw hitches.
	 */
	public void prewarm() {
		if (!RenderSystem.isOnRenderThread() || !isAvailable()) {
			return;
		}
		try {
			VulkanEncoderBridge bridge = bridgeFor(RenderSystem.getDevice());
			if (bridge == null) {
				return;
			}
			VulkanDevice vkDev = bridge.ephemera$device();
			VulkanCommandEncoder encoder = (VulkanCommandEncoder) bridge;
			ensureInitialized(vkDev);
			RenderTarget target = mainRenderTarget();
			if (target != null && target.getColorTexture() != null && target.getDepthTexture() != null) {
				int colorFmt = VulkanConst.toVk(target.getColorTexture().getFormat());
				int depthFmt = VulkanConst.toVk(target.getDepthTexture().getFormat());
				ensureGraphicsPipelines(vkDev, encoder, colorFmt, depthFmt);
			}
		} catch (Throwable t) {
			disable(t);
		}
	}

	/**
	 * Called at the start of {@code prepareRegional} / {@code reuseRegional} before any uploads.
	 * Prepares BOTH SOLID and CUTOUT graphics pipelines before returning {@code true} so that any
	 * shader/pipeline failure falls back to indexed draws on the exact same frame with zero missing
	 * terrain sections.
	 */
	public boolean beginFrame() {
		clearFrame();
		if (!isAvailable()) {
			return false;
		}
		try {
			GpuDevice gpu = RenderSystem.getDevice();
			VulkanEncoderBridge bridge = bridgeFor(gpu);
			if (bridge == null) {
				return false;
			}
			VulkanDevice vkDev = bridge.ephemera$device();
			VulkanCommandEncoder encoder = (VulkanCommandEncoder) bridge;
			ensureInitialized(vkDev);
			RenderTarget target = mainRenderTarget();
			if (target == null || target.getColorTexture() == null || target.getDepthTexture() == null) {
				return false;
			}
			int colorFmt = VulkanConst.toVk(target.getColorTexture().getFormat());
			int depthFmt = VulkanConst.toVk(target.getDepthTexture().getFormat());
			if (!ensureGraphicsPipelines(vkDev, encoder, colorFmt, depthFmt)) {
				return false;
			}
			arena.beginFrame(vkDev, encoder);
			frameDevice = gpu;
			frameBridge = bridge;
			return true;
		} catch (Throwable t) {
			disable(t);
			return false;
		}
	}

	private static @Nullable RenderTarget mainRenderTarget() {
		Minecraft mc = Minecraft.getInstance();
		return mc != null && mc.gameRenderer != null ? mc.gameRenderer.mainRenderTarget() : null;
	}

	public int arenaEpoch() {
		return arena != null ? arena.epoch() : -1;
	}

	public boolean isFrameReady() {
		return frameBridge != null && frameDevice == RenderSystem.tryGetDevice();
	}

	public int computeGroupLimit() {
		return computeGroupLimit;
	}

	public int computeMeshletLimit() {
		return computeMeshletLimit;
	}

	public @Nullable VulkanMeshSectionHandle uploadSection(SectionLayout layout, float visibility) {
		VulkanMeshArena currentArena = arena;
		VulkanEncoderBridge bridge = frameBridge;
		if (currentArena == null || bridge == null || !isFrameReady()) {
			return null;
		}
		BakedSectionMeshlets baked = layout.peekCpuMeshlets();
		if (baked == null) {
			return null;
		}
		try {
			VulkanMeshSectionHandle handle = currentArena.uploadSection((VulkanCommandEncoder) bridge, bridge, baked, visibility);
			if (handle != null) {
				BakedSectionMeshlets claimed = layout.claimCpuMeshlets();
				MemoryPressurePolicy.recordHeapReclaimed(SectionLayout.recycleCpuMeshlets(claimed));
			}
			return handle;
		} catch (Throwable t) {
			disable(t);
			BakedSectionMeshlets claimed = layout.claimCpuMeshlets();
			MemoryPressurePolicy.recordHeapReclaimed(SectionLayout.recycleCpuMeshlets(claimed));
			return null;
		}
	}

	/**
	 * Makes uploads possible before {@link #beginFrame()} runs this frame, e.g. from the terrain
	 * upload pass. Unlike {@code beginFrame} it does not advance the arena's frame ring.
	 */
	public boolean beginUploads() {
		if (isFrameReady()) {
			return true;
		}
		if (!isAvailable() || arena == null) {
			return false;
		}
		GpuDevice gpu = RenderSystem.getDevice();
		VulkanEncoderBridge bridge = bridgeFor(gpu);
		if (bridge == null) {
			return false;
		}
		frameDevice = gpu;
		frameBridge = bridge;
		return true;
	}

	/** Records the section copies gathered since the last flush, one per destination pool. */
	public void flushUploads() {
		VulkanMeshArena currentArena = arena;
		VulkanEncoderBridge bridge = frameBridge;
		if (currentArena == null || bridge == null) {
			return;
		}
		try {
			currentArena.flushUploads((VulkanCommandEncoder) bridge, bridge);
		} catch (Throwable t) {
			disable(t);
		}
	}

	public void releaseSection(@Nullable VulkanMeshSectionHandle handle) {
		VulkanMeshArena currentArena = arena;
		if (handle != null && currentArena != null) {
			currentArena.deferFreeSection(handle);
		}
	}

	public void resetSections() {
		clearFrame();
		if (arena != null && device != null) {
			try {
				arena.resetAllSections(device.createCommandEncoder());
			} catch (Throwable t) {
				disable(t);
			}
		}
	}

	private void clearFrame() {
		frameBridge = null;
		frameDevice = null;
		frameSolidTasks = 0;
		frameCutoutTasks = 0;
		frameActiveLayerMask = 0;
	}

	/**
	 * Prepares per-frame GPU culling uniforms & task lists directly in mapped ReBAR ring buffers.
	 * In Task+Mesh mode: zero compute dispatch, zero compute->mesh barrier, zero transfer barriers
	 * on steady frames! In compute fallback mode: runs the compute culling dispatch.
	 */
	public boolean prepareFrame(int[] solidTasks, int solidTaskCount,
							 int[] cutoutTasks, int cutoutTaskCount,
							 long taskListVersion, int activeLayerMask,
							 MeshVisibilityBatch visibilityBatch,
							 Matrix4fc modelView, Matrix4fc projection,
							 int camBlockX, int camBlockY, int camBlockZ,
							 float camOffX, float camOffY, float camOffZ,
							 int atlasW, int atlasH,
							 boolean fogCull, float envEnd, float rdEnd, boolean dirCull) {
		frameSolidTasks = 0;
		frameCutoutTasks = 0;
		frameActiveLayerMask = 0;
		int totalTasks = solidTaskCount + cutoutTaskCount;
		if (arena == null || !isFrameReady() || totalTasks <= 0 || activeLayerMask == 0 || projection == null
			|| (!taskShaderMode && solidTaskCount > computeGroupLimit)
			|| pipelinePolicy.solidPipeline() == 0L || pipelinePolicy.cutoutPipeline() == 0L) {
			return false;
		}
		try {
			VulkanEncoderBridge bridge = frameBridge;
			VulkanCommandEncoder encoder = (VulkanCommandEncoder) bridge;
			arena.flushUploads(encoder, bridge);

			if (visibilityBatch.size() > 0) {
				arena.uploadVisibilityUpdates(encoder, bridge, visibilityBatch);
			}
			arena.syncVisibilityRing(encoder);
			arena.writeTaskLists(encoder, solidTasks, solidTaskCount, cutoutTasks, cutoutTaskCount, taskListVersion);

			// projection * modelView (camera-relative space): the frustum planes, and the Mvp until a
			// draw replaces it with the projection the level pass binds.
			clipMatrix.set(projection).mul(modelView);
			frameModelView.set(modelView);
			boolean gpuFrustumCull = EphemeraCommon.config().terrainVulkanGpuCulling;
			if (gpuFrustumCull) {
				clipMatrix.get(clipFloats);
				VulkanFrustumMath.extractPlanes(clipFloats, true, frustumPlanes);
			}

			// Write 256-byte CullParams UBO straight into mapped ReBAR ring buffer (zero vkCmdUpdateBuffer!)
			VulkanMeshArena.GpuBuf cullParams = arena.cullParamsBuf();
			long cp = cullParams.mappedPtr;
			if (gpuFrustumCull) {
				float[] planes = frustumPlanes;
				for (int i = 0; i < VulkanFrustumMath.PLANE_FLOATS; i++) {
					MemoryUtil.memPutFloat(cp + ((long) i << 2), planes[i]);
				}
			} else {
				MemoryUtil.memSet(cp, 0, (long) VulkanFrustumMath.PLANE_FLOATS << 2);
			}
			MemoryUtil.memPutInt(cp + 96L, camBlockX);
			MemoryUtil.memPutInt(cp + 100L, camBlockY);
			MemoryUtil.memPutInt(cp + 104L, camBlockZ);
			MemoryUtil.memPutInt(cp + 108L, solidTaskCount);
			MemoryUtil.memPutFloat(cp + 112L, camOffX);
			MemoryUtil.memPutFloat(cp + 116L, camOffY);
			MemoryUtil.memPutFloat(cp + 120L, camOffZ);
			MemoryUtil.memPutFloat(cp + 124L, envEnd);
			MemoryUtil.memPutFloat(cp + 128L, rdEnd);
			MemoryUtil.memPutFloat(cp + 132L, fogCull ? 1.0f : 0.0f);
			MemoryUtil.memPutFloat(cp + 136L, dirCull ? 1.0f : 0.0f);
			MemoryUtil.memPutFloat(cp + 140L, 0.5f);
			MemoryUtil.memPutInt(cp + 144L, computeMeshletLimit);
			MemoryUtil.memPutInt(cp + 148L, gpuFrustumCull ? 1 : 0);
			MemoryUtil.memPutInt(cp + 152L, 0);
			MemoryUtil.memPutInt(cp + 156L, 0);
			arena.flushAllocation(cullParams, VulkanMeshArena.CULL_PARAMS_BYTES);

			// Write MeshFrame UBO straight into mapped ReBAR ring buffer (80 bytes on lean default path; 112 with held light / compute fallback)
			VulkanMeshArena.GpuBuf meshFrame = arena.meshFrameBuf();
			long mf = meshFrame.mappedPtr;
			writeMatrix(mf, clipMatrix);
			MemoryUtil.memPutInt(mf + 64L, atlasW);
			MemoryUtil.memPutInt(mf + 68L, atlasH);
			MemoryUtil.memPutInt(mf + 72L, 0);
			MemoryUtil.memPutInt(mf + 76L, 0);
			if (compiledHeldWorldLight || !taskShaderMode) {
				if (compiledHeldWorldLight && HeldWorldLightTracker.isEmitting()) {
					MemoryUtil.memPutFloat(mf + 80L, HeldWorldLightTracker.relX());
					MemoryUtil.memPutFloat(mf + 84L, HeldWorldLightTracker.relY());
					MemoryUtil.memPutFloat(mf + 88L, HeldWorldLightTracker.relZ());
					MemoryUtil.memPutFloat(mf + 92L, HeldWorldLightTracker.invRadius());
					MemoryUtil.memPutFloat(mf + 96L, HeldWorldLightTracker.blockLight240());
				} else {
					MemoryUtil.memPutFloat(mf + 80L, 0.0f);
					MemoryUtil.memPutFloat(mf + 84L, 0.0f);
					MemoryUtil.memPutFloat(mf + 88L, 0.0f);
					MemoryUtil.memPutFloat(mf + 92L, 0.0f);
					MemoryUtil.memPutFloat(mf + 96L, 0.0f);
				}
				MemoryUtil.memPutFloat(mf + 100L, 0.0f);
				MemoryUtil.memPutFloat(mf + 104L, 0.0f);
				MemoryUtil.memPutFloat(mf + 108L, 0.0f);
				arena.flushAllocation(meshFrame, VulkanMeshArena.MESH_FRAME_BYTES);
			} else {
				arena.flushAllocation(meshFrame, 80L);
			}

			if (!taskShaderMode) {
				VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
				VulkanMeshArena.GpuBuf indirect = arena.indirectCmdBuf();
				indirectResetBuf.clear();
				for (int w : INITIAL_INDIRECT_WORDS) {
					indirectResetBuf.putInt(w);
				}
				indirectResetBuf.flip();
				bridge.ephemera$recordBufferTransferWrite(indirect.buffer, 0L, VulkanMeshArena.INDIRECT_CMD_BYTES);
				VK12.vkCmdUpdateBuffer(cmd, indirect.buffer, 0L, indirectResetBuf);
				bridge.ephemera$flushBarriers();

				VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, computePipeline);
				pushComputeDescriptors(cmd, cullParams, arena.visibleTasksBuf(), arena.sectionMetaBuf,
					arena.meshletBuf, arena.visibleMeshletsBuf(), indirect);
				VK12.vkCmdDispatch(cmd, solidTaskCount, 1, 1);
				bridge.ephemera$barrierComputeToMeshDraw();
			}

			frameSolidTasks = solidTaskCount;
			frameCutoutTasks = cutoutTaskCount;
			frameActiveLayerMask = activeLayerMask;
			return true;
		} catch (Throwable t) {
			disable(t);
			return false;
		}
	}

	public boolean hasLayerDraw(ChunkSectionLayer layer) {
		if (arena == null || !isFrameReady()) {
			return false;
		}
		int ord = layer.ordinal();
		if (ord >= 2 || (frameActiveLayerMask & (1 << ord)) == 0) {
			return false;
		}
		if (taskShaderMode) {
			return ord == 0 ? frameSolidTasks > 0 : frameCutoutTasks > 0;
		}
		return frameSolidTasks > 0;
	}

	/**
	 * Executes GPU-driven mesh draws for the opaque terrain layer inside the open {@link RenderPass}.
	 *
	 * @param descriptorsAlreadyPushed true when an earlier mesh layer in the same render pass
	 *                                 already pushed the shared descriptor set
	 */
	public boolean drawLayer(RenderPass pass, ChunkSectionLayer layer, RenderTarget target,
							 GpuTextureView atlas, GpuSampler atlasSampler,
							 GpuTextureView lightmap, GpuSampler lightmapSampler,
							 boolean descriptorsAlreadyPushed) {
		if (!hasLayerDraw(layer)) {
			return false;
		}
		try {
			if (!(pass instanceof RenderPassBackendAccessor access)
				|| !(access.ephemera$backend() instanceof VulkanRenderPassBridge rp)
				|| !rp.ephemera$hasDepth() || rp.ephemera$device() != device || rp.ephemera$encoder() != frameBridge) {
				return false;
			}
			if (target.getColorTexture() == null || target.getDepthTexture() == null) {
				return false;
			}
			int colorFmt = VulkanConst.toVk(target.getColorTexture().getFormat());
			int depthFmt = VulkanConst.toVk(target.getDepthTexture().getFormat());
			GpuBufferSlice projSlice = RenderSystem.getProjectionMatrixBuffer();
			GpuBufferSlice fogSlice = RenderSystem.getShaderFog();
			GpuBuffer globalsBuf = RenderSystem.getGlobalSettingsUniform();
			if (!validUniform(projSlice) || !validUniform(fogSlice)
				|| !(globalsBuf instanceof VulkanGpuBuffer vkGlobals) || vkGlobals.isClosed()
				|| !(atlas instanceof VulkanGpuTextureView vkAtlas) || vkAtlas.isClosed()
				|| !(atlasSampler instanceof VulkanGpuSampler vkAtlasSampler)
				|| !(lightmap instanceof VulkanGpuTextureView vkLightmap) || vkLightmap.isClosed()
				|| !(lightmapSampler instanceof VulkanGpuSampler vkLightmapSampler)) {
				return false;
			}

			if (colorFmt != compiledColorFormat || depthFmt != compiledDepthFormat) {
				if (!ensureGraphicsPipelines(rp.ephemera$device(), rp.ephemera$encoder(), colorFmt, depthFmt)) {
					return false;
				}
				descriptorsAlreadyPushed = false;
			}
			long vkPipeline = layer == ChunkSectionLayer.SOLID ? pipelinePolicy.solidPipeline() : pipelinePolicy.cutoutPipeline();
			if (vkPipeline == 0L) {
				return false;
			}

			VkCommandBuffer cmd = rp.ephemera$commandBuffer();
			VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, vkPipeline);
			rp.ephemera$invalidateAfterExternalDraw();

			if (!descriptorsAlreadyPushed) {
				// The bound projection adds view bobbing and screen effects to the camera's.
				Matrix4fc levelProjection = ProjectionCapture.lookup(projSlice);
				if (levelProjection != null) {
					VulkanMeshArena.GpuBuf meshFrame = arena.meshFrameBuf();
					writeMatrix(meshFrame.mappedPtr, mvpMatrix.set(levelProjection).mul(frameModelView));
					arena.flushAllocation(meshFrame, 64L);
				}
				pushGraphicsDescriptors(cmd, projSlice, fogSlice, vkGlobals,
					arena.meshFrameBuf(), arena.cullParamsBuf(), vkAtlas, vkAtlasSampler, vkLightmap, vkLightmapSampler);
			}

			int layerIdx = layer == ChunkSectionLayer.SOLID ? 0 : 1;
			if (taskShaderMode) {
				int taskOffset = layerIdx == 0 ? 0 : frameSolidTasks;
				int taskCount = layerIdx == 0 ? frameSolidTasks : frameCutoutTasks;
				while (taskCount > 0) {
					int groups = Math.min(taskCount, taskGroupLimit);
					pushConstants(cmd, EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT, taskOffset, layerIdx);
					EXTMeshShader.vkCmdDrawMeshTasksEXT(cmd, groups, 1, 1);
					taskOffset += groups;
					taskCount -= groups;
				}
			} else {
				int visOffset = layerIdx * VulkanMeshArena.MAX_VISIBLE_MESHLETS_PER_LAYER;
				pushConstants(cmd, EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT, visOffset, computeMeshletLimit);
				EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT(cmd, arena.indirectCmdBuf().buffer, layerIdx * 12L, 1, 12);
			}
			return true;
		} catch (Throwable t) {
			disable(t);
			return false;
		}
	}

	private void writeMatrix(long address, Matrix4fc matrix) {
		matrix.get(clipFloats);
		for (int i = 0; i < 16; i++) {
			MemoryUtil.memPutFloat(address + ((long) i << 2), clipFloats[i]);
		}
	}

	private static boolean validUniform(@Nullable GpuBufferSlice slice) {
		return slice != null && slice.buffer() instanceof VulkanGpuBuffer buffer && !buffer.isClosed();
	}

	private void ensureInitialized(VulkanDevice vkDev) {
		if (device == vkDev && arena != null) {
			return;
		}
		if (device != null) {
			closeDevice(device);
		}
		device = vkDev;
		VulkanModernCapabilities.Snapshot limits = VulkanModernCapabilities.get();
		taskShaderMode = limits.taskShaderEnabled();
		taskGroupLimit = limits.maxTaskWorkGroupCountX();
		computeGroupLimit = limits.maxComputeWorkGroupCountX();
		computeMeshletLimit = Math.min(limits.maxMeshWorkGroupCountX(), VulkanMeshArena.MAX_VISIBLE_MESHLETS_PER_LAYER);
		taskBallotMode = false;
		pipelineCache = VulkanPipelineCacheStore.getOrCreate(vkDev.vkDevice());
		ensureDescriptorTemplate();
		arena = new VulkanMeshArena(vkDev, taskShaderMode);
		if (!taskShaderMode) {
			createComputePipeline(vkDev);
		}
		createMeshLayoutsAndModules(vkDev);
		VulkanModernCapabilities.setMeshEngineActive(true);
		LOGGER.info("Initialized Nvidium-class VK_EXT_mesh_shader terrain engine on {} (mode={}, taskCompaction={}, 64 MB VRAM quad pool, ReBAR ring buffers, 32-quad Wave32/Warp32 meshlets)",
			VulkanModernCapabilities.get().deviceName(),
			taskShaderMode ? "Task+Mesh single-pass" : "Compute+Mesh fallback",
			!taskShaderMode ? "n/a" : taskBallotMode ? "subgroupBallot" : "shared atomicAdd");
	}

	private void createComputePipeline(VulkanDevice vkDev) {
		VkDevice dev = vkDev.vkDevice();
		long compModule = VulkanMeshShaders.compileShaderModule(dev, "ephemera_cull_meshlets.comp",
			VulkanMeshShaders.CULL_COMPUTE_GLSL, Shaderc.shaderc_compute_shader);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(6, stack);
			bindings.get(0).binding(0).descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT);
			for (int i = 1; i <= 5; i++) {
				bindings.get(i).binding(i).descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT);
			}
			VkDescriptorSetLayoutCreateInfo dsInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
				.sType$Default()
				.flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
				.pBindings(bindings);
			LongBuffer out = stack.callocLong(1);
			checkVk(VK12.vkCreateDescriptorSetLayout(dev, dsInfo, null, out), "vkCreateDescriptorSetLayout(compute)");
			computeSetLayout = out.get(0);

			VkPipelineLayoutCreateInfo plInfo = VkPipelineLayoutCreateInfo.calloc(stack)
				.sType$Default()
				.pSetLayouts(stack.longs(computeSetLayout));
			checkVk(VK12.vkCreatePipelineLayout(dev, plInfo, null, out), "vkCreatePipelineLayout(compute)");
			computePipelineLayout = out.get(0);

			VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
				.sType$Default()
				.stage(VK12.VK_SHADER_STAGE_COMPUTE_BIT)
				.module(compModule)
				.pName(stack.UTF8("main"));
			VkComputePipelineCreateInfo.Buffer cpInfo = VkComputePipelineCreateInfo.calloc(1, stack)
				.sType$Default()
				.stage(stage)
				.layout(computePipelineLayout);
			out.put(0, 0L);
			int result = VK12.vkCreateComputePipelines(dev, pipelineCache, cpInfo, null, out);
			computePipeline = out.get(0);
			checkVk(result, "vkCreateComputePipelines");
		} finally {
			VK12.vkDestroyShaderModule(dev, compModule, null);
		}
	}

	private void createMeshLayoutsAndModules(VulkanDevice vkDev) {
		VkDevice dev = vkDev.vkDevice();
		if (taskShaderMode) {
			taskBallotMode = false;
			if (VulkanModernCapabilities.get().taskSubgroupBallot()) {
				try {
					taskShaderModule = VulkanMeshShaders.compileShaderModule(dev, "ephemera_terrain_ballot.task",
						VulkanMeshShaders.TERRAIN_TASK_BALLOT_GLSL, Shaderc.shaderc_task_shader);
					taskBallotMode = true;
				} catch (RuntimeException e) {
					LOGGER.warn("Subgroup-ballot Task Shader failed to compile; falling back to shared-atomic compaction: {}", e.toString());
				}
			}
			if (!taskBallotMode) {
				taskShaderModule = VulkanMeshShaders.compileShaderModule(dev, "ephemera_terrain.task",
					VulkanMeshShaders.TERRAIN_TASK_GLSL, Shaderc.shaderc_task_shader);
			}
			meshShaderModule = VulkanMeshShaders.compileShaderModule(dev, "ephemera_terrain_task.mesh",
				VulkanMeshShaders.TERRAIN_MESH_TASK_GLSL, Shaderc.shaderc_mesh_shader);
		} else {
			meshShaderModule = VulkanMeshShaders.compileShaderModule(dev, "ephemera_terrain_compute.mesh",
				VulkanMeshShaders.computeMeshGlsl(), Shaderc.shaderc_mesh_shader);
		}

		int taskStage = EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT;
		int meshStage = EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT;
		int fragStage = VK12.VK_SHADER_STAGE_FRAGMENT_BIT;
		int geomStages = taskShaderMode ? (taskStage | meshStage) : meshStage;
		int bindingCount = taskShaderMode ? 12 : 10;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(bindingCount, stack);
			bindings.get(0).binding(0).descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(taskShaderMode ? taskStage : meshStage);
			bindings.get(1).binding(1).descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(fragStage);
			bindings.get(2).binding(2).descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(taskShaderMode ? fragStage : (meshStage | fragStage));
			bindings.get(3).binding(3).descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags((taskShaderMode ? (taskStage | meshStage) : meshStage) | fragStage);
			bindings.get(4).binding(4).descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(fragStage);
			bindings.get(5).binding(5).descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(fragStage);
			bindings.get(6).binding(6).descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(meshStage);
			bindings.get(7).binding(7).descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(geomStages);
			bindings.get(8).binding(8).descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(taskShaderMode ? taskStage : meshStage);
			bindings.get(9).binding(9).descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(taskShaderMode ? taskStage : meshStage);
			if (taskShaderMode) {
				bindings.get(10).binding(10).descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(taskStage);
				bindings.get(11).binding(11).descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(taskStage);
			}

			VkDescriptorSetLayoutCreateInfo dsInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
				.sType$Default()
				.flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
				.pBindings(bindings);
			LongBuffer out = stack.callocLong(1);
			checkVk(VK12.vkCreateDescriptorSetLayout(dev, dsInfo, null, out), "vkCreateDescriptorSetLayout(mesh)");
			meshSetLayout = out.get(0);

			VkPushConstantRange.Buffer pcRange = VkPushConstantRange.calloc(1, stack)
				.stageFlags(taskShaderMode ? taskStage : meshStage)
				.offset(0)
				.size(8);
			VkPipelineLayoutCreateInfo plInfo = VkPipelineLayoutCreateInfo.calloc(stack)
				.sType$Default()
				.pSetLayouts(stack.longs(meshSetLayout))
				.pPushConstantRanges(pcRange);
			checkVk(VK12.vkCreatePipelineLayout(dev, plInfo, null, out), "vkCreatePipelineLayout(mesh)");
			meshPipelineLayout = out.get(0);
		}
	}

	private boolean ensureGraphicsPipelines(VulkanDevice vkDev, VulkanCommandEncoder encoder,
											int colorFormat, int depthFormat) {
		int gateVersion = VisualsRuntime.gateVersion();
		if (compiledVisualValid
			&& gateVersion == compiledVisualGateVersion
			&& colorFormat == compiledColorFormat && depthFormat == compiledDepthFormat
			&& !pipelinePolicy.hasFailed()
			&& pipelinePolicy.solidPipeline() != 0L && pipelinePolicy.cutoutPipeline() != 0L) {
			return true;
		}
		EphemeraConfig cfg = EphemeraCommon.config();
		boolean smoothFog = VisualsRuntime.smoothFog();
		boolean dither = VisualsRuntime.gradientDithering();
		float ditherStrength = cfg.visualDitherStrength;
		boolean horizon = VisualsRuntime.atmosphericHorizon();
		boolean heldWorldLight = VisualsRuntime.heldWorldLight();
		// Primitive compare first: the steady-state path never allocates a VisualKey / Options record.
		if (!pipelinePolicy.hasFailed()
			&& pipelinePolicy.solidPipeline() != 0L && pipelinePolicy.cutoutPipeline() != 0L
			&& colorFormat == compiledColorFormat && depthFormat == compiledDepthFormat
			&& compiledVisualValid
			&& smoothFog == compiledSmoothFog && dither == compiledDither && horizon == compiledHorizon
			&& heldWorldLight == compiledHeldWorldLight
			&& Float.compare(ditherStrength, compiledDitherStrength) == 0) {
			compiledVisualGateVersion = gateVersion;
			return true;
		}
		VulkanMeshPipelinePolicy.VisualKey key = new VulkanMeshPipelinePolicy.VisualKey(smoothFog, dither, ditherStrength, horizon, heldWorldLight);
		ShaderSourcePatcher.Options visualOpts = new ShaderSourcePatcher.Options(smoothFog, dither, ditherStrength, horizon);
		VkDevice dev = vkDev.vkDevice();
		boolean ready = pipelinePolicy.ensureReady(
			colorFormat, depthFormat, key, false,
			(cf, df, vk) -> {
				long activeMeshModule = resolveMeshShaderModule(dev, vk.heldWorldLight());
				float cutoutThreshold = parseAlphaCutout(ChunkSectionLayer.CUTOUT.pipeline(), 0.1f);
				long builtSolid = 0L;
				try {
					builtSolid = buildMeshGraphicsPipeline(dev, activeMeshModule, ChunkSectionLayer.SOLID.pipeline(), 0.0f, visualOpts, cf, df);
					long builtCutout = buildMeshGraphicsPipeline(dev, activeMeshModule, ChunkSectionLayer.CUTOUT.pipeline(), cutoutThreshold, visualOpts, cf, df);
					return new VulkanMeshPipelinePolicy.PipelinePair(builtSolid, builtCutout);
				} catch (Throwable t) {
					if (builtSolid != 0L) {
						long cleanup = builtSolid;
						encoder.queueForDestroy(() -> VK12.vkDestroyPipeline(dev, cleanup, null));
					}
					throw t;
				}
			},
			oldHandle -> encoder.queueForDestroy(() -> VK12.vkDestroyPipeline(dev, oldHandle, null))
		);
		if (!ready) {
			disable(new IllegalStateException("Vulkan mesh graphics pipelines failed to build for formats (" + colorFormat + ", " + depthFormat + ")"));
			return false;
		}
		compiledColorFormat = colorFormat;
		compiledDepthFormat = depthFormat;
		compiledSmoothFog = smoothFog;
		compiledDither = dither;
		compiledDitherStrength = ditherStrength;
		compiledHorizon = horizon;
		compiledHeldWorldLight = heldWorldLight;
		compiledVisualGateVersion = gateVersion;
		compiledVisualValid = true;
		return true;
	}

	private long resolveMeshShaderModule(VkDevice dev, boolean heldWorldLight) {
		if (!heldWorldLight || !taskShaderMode) {
			return meshShaderModule;
		}
		if (heldLightMeshShaderModule == 0L) {
			heldLightMeshShaderModule = VulkanMeshShaders.compileShaderModule(dev, "ephemera_terrain_task_heldlight.mesh",
				VulkanMeshShaders.taskMeshGlsl(true), Shaderc.shaderc_mesh_shader);
		}
		return heldLightMeshShaderModule;
	}

	private long buildMeshGraphicsPipeline(VkDevice dev, long activeMeshModule, RenderPipeline template, float alphaCutout,
										   ShaderSourcePatcher.Options visualOpts, int colorFormat, int depthFormat) {
		String fragGlsl = VulkanMeshShaders.buildFragmentGlsl(alphaCutout, visualOpts);
		long fragModule = VulkanMeshShaders.compileShaderModule(dev,
			alphaCutout > 0.0f ? "ephemera_terrain_cutout.frag" : "ephemera_terrain_solid.frag",
			fragGlsl, Shaderc.shaderc_fragment_shader);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			ByteBuffer entry = stack.UTF8("main");
			int stageCount = taskShaderMode ? 3 : 2;
			VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(stageCount, stack);
			int s = 0;
			if (taskShaderMode) {
				stages.get(s++).sType$Default().stage(EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT).module(taskShaderModule).pName(entry);
			}
			stages.get(s++).sType$Default().stage(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT).module(activeMeshModule).pName(entry);
			stages.get(s).sType$Default().stage(VK12.VK_SHADER_STAGE_FRAGMENT_BIT).module(fragModule).pName(entry);

			VkPipelineRasterizationStateCreateInfo raster = VkPipelineRasterizationStateCreateInfo.calloc(stack)
				.sType$Default()
				.polygonMode(VK12.VK_POLYGON_MODE_FILL)
				.cullMode(template.isCull() ? VK12.VK_CULL_MODE_BACK_BIT : VK12.VK_CULL_MODE_NONE)
				.frontFace(VK12.VK_FRONT_FACE_CLOCKWISE)
				.lineWidth(1.0f);

			DepthStencilState ds = template.getDepthStencilState();
			VkPipelineDepthStencilStateCreateInfo depthStencil = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
				.sType$Default()
				.depthTestEnable(ds != null)
				.depthWriteEnable(ds != null && ds.writeDepth())
				.depthCompareOp(ds != null ? VulkanConst.toVk(ds.depthTest()) : VK12.VK_COMPARE_OP_LESS_OR_EQUAL);

			VkPipelineColorBlendAttachmentState.Buffer blendAtt = VkPipelineColorBlendAttachmentState.calloc(1, stack)
				.colorWriteMask(VK12.VK_COLOR_COMPONENT_R_BIT | VK12.VK_COLOR_COMPONENT_G_BIT
					| VK12.VK_COLOR_COMPONENT_B_BIT | VK12.VK_COLOR_COMPONENT_A_BIT)
				.blendEnable(false);
			VkPipelineColorBlendStateCreateInfo colorBlend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
				.sType$Default()
				.pAttachments(blendAtt);

			VkPipelineViewportStateCreateInfo viewport = VkPipelineViewportStateCreateInfo.calloc(stack)
				.sType$Default()
				.viewportCount(1)
				.scissorCount(1);

			VkPipelineMultisampleStateCreateInfo msaa = VkPipelineMultisampleStateCreateInfo.calloc(stack)
				.sType$Default()
				.rasterizationSamples(VK12.VK_SAMPLE_COUNT_1_BIT)
				.sampleShadingEnable(false);

			VkPipelineDynamicStateCreateInfo dynamic = VkPipelineDynamicStateCreateInfo.calloc(stack)
				.sType$Default()
				.pDynamicStates(stack.ints(VK12.VK_DYNAMIC_STATE_VIEWPORT, VK12.VK_DYNAMIC_STATE_SCISSOR));

			VkPipelineRenderingCreateInfoKHR rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack)
				.sType$Default()
				.pColorAttachmentFormats(stack.ints(colorFormat))
				.depthAttachmentFormat(depthFormat);

			VkGraphicsPipelineCreateInfo.Buffer gpInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack)
				.sType$Default()
				.pStages(stages)
				.pRasterizationState(raster)
				.pDepthStencilState(depthStencil)
				.pColorBlendState(colorBlend)
				.pViewportState(viewport)
				.pMultisampleState(msaa)
				.pDynamicState(dynamic)
				.layout(meshPipelineLayout)
				.pNext(rendering);

			LongBuffer out = stack.callocLong(1);
			int result = VK12.vkCreateGraphicsPipelines(dev, pipelineCache, gpInfo, null, out);
			long pipeline = out.get(0);
			if (result != VK12.VK_SUCCESS) {
				if (pipeline != 0L) {
					VK12.vkDestroyPipeline(dev, pipeline, null);
				}
				checkVk(result, "vkCreateGraphicsPipelines(mesh)");
			}
			return pipeline;
		} finally {
			VK12.vkDestroyShaderModule(dev, fragModule, null);
		}
	}

	private void pushComputeDescriptors(VkCommandBuffer cmd,
										VulkanMeshArena.GpuBuf cullParams,
										VulkanMeshArena.GpuBuf visSections,
										VulkanMeshArena.GpuBuf sectionMeta,
										VulkanMeshArena.GpuBuf meshlets,
										VulkanMeshArena.GpuBuf visMeshlets,
										VulkanMeshArena.GpuBuf indirect) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkDescriptorBufferInfo.Buffer bufs = VkDescriptorBufferInfo.calloc(6, stack);
			bufs.get(0).buffer(cullParams.buffer).offset(0L).range(VulkanMeshArena.CULL_PARAMS_BYTES);
			bufs.get(1).buffer(visSections.buffer).offset(0L).range(VK12.VK_WHOLE_SIZE);
			bufs.get(2).buffer(sectionMeta.buffer).offset(0L).range(VK12.VK_WHOLE_SIZE);
			bufs.get(3).buffer(meshlets.buffer).offset(0L).range(VK12.VK_WHOLE_SIZE);
			bufs.get(4).buffer(visMeshlets.buffer).offset(0L).range(VK12.VK_WHOLE_SIZE);
			bufs.get(5).buffer(indirect.buffer).offset(0L).range(VulkanMeshArena.INDIRECT_CMD_BYTES);

			VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(6, stack);
			for (int i = 0; i < 6; i++) {
				VkWriteDescriptorSet w = writes.get(i).sType$Default()
					.dstBinding(i)
					.descriptorCount(1)
					.descriptorType(i == 0 ? VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER : VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
				MemoryUtil.memPutAddress(w.address() + VkWriteDescriptorSet.PBUFFERINFO, bufs.address(i));
			}
			KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, computePipelineLayout, 0, writes);
		}
	}

	private void pushGraphicsDescriptors(VkCommandBuffer cmd,
										 GpuBufferSlice projSlice, GpuBufferSlice fogSlice, VulkanGpuBuffer globalsBuf,
										 VulkanMeshArena.GpuBuf meshFrame, VulkanMeshArena.GpuBuf cullParams,
										 VulkanGpuTextureView atlas, VulkanGpuSampler atlasSampler,
										 VulkanGpuTextureView lightmap, VulkanGpuSampler lightmapSampler) {
		int bufCount = taskShaderMode ? 10 : 8;
		int writeCount = taskShaderMode ? 12 : 10;
		if (meshWritesAddr != 0L && RenderSystem.isOnRenderThread()) {
			// Template already holds sType/binding/type/count, info links, static offsets/ranges and
			// image layouts: only patch the per-frame handles, then push straight from native memory.
			long b = meshBufInfosAddr;
			putBufferInfo(b, projSlice);
			putBufferInfo(b + VkDescriptorBufferInfo.SIZEOF, fogSlice);
			putBufferInfo(b + 2L * VkDescriptorBufferInfo.SIZEOF, globalsBuf);
			MemoryUtil.memPutLong(b + 3L * VkDescriptorBufferInfo.SIZEOF + VkDescriptorBufferInfo.BUFFER, meshFrame.buffer);
			MemoryUtil.memPutLong(b + 4L * VkDescriptorBufferInfo.SIZEOF + VkDescriptorBufferInfo.BUFFER, arena.quadBuf.buffer);
			MemoryUtil.memPutLong(b + 5L * VkDescriptorBufferInfo.SIZEOF + VkDescriptorBufferInfo.BUFFER, arena.meshletBuf.buffer);
			MemoryUtil.memPutLong(b + 6L * VkDescriptorBufferInfo.SIZEOF + VkDescriptorBufferInfo.BUFFER, arena.sectionMetaBuf.buffer);
			MemoryUtil.memPutLong(b + 7L * VkDescriptorBufferInfo.SIZEOF + VkDescriptorBufferInfo.BUFFER,
				taskShaderMode ? arena.visibleTasksBuf().buffer : arena.visibleMeshletsBuf().buffer);
			if (taskShaderMode) {
				MemoryUtil.memPutLong(b + 8L * VkDescriptorBufferInfo.SIZEOF + VkDescriptorBufferInfo.BUFFER, cullParams.buffer);
				MemoryUtil.memPutLong(b + 9L * VkDescriptorBufferInfo.SIZEOF + VkDescriptorBufferInfo.BUFFER, arena.sectionVisBuf().buffer);
			}
			long im = meshImgInfosAddr;
			MemoryUtil.memPutLong(im + VkDescriptorImageInfo.SAMPLER, atlasSampler.vkSampler());
			MemoryUtil.memPutLong(im + VkDescriptorImageInfo.IMAGEVIEW, atlas.vkImageView());
			MemoryUtil.memPutLong(im + VkDescriptorImageInfo.SIZEOF + VkDescriptorImageInfo.SAMPLER, lightmapSampler.vkSampler());
			MemoryUtil.memPutLong(im + VkDescriptorImageInfo.SIZEOF + VkDescriptorImageInfo.IMAGEVIEW, lightmap.vkImageView());
			KHRPushDescriptor.nvkCmdPushDescriptorSetKHR(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, meshPipelineLayout, 0, writeCount, meshWritesAddr);
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkDescriptorBufferInfo.Buffer bufs = VkDescriptorBufferInfo.calloc(bufCount, stack);
			bufs.get(0).buffer(((VulkanGpuBuffer) projSlice.buffer()).vkBuffer()).offset(projSlice.offset()).range(projSlice.length());
			bufs.get(1).buffer(((VulkanGpuBuffer) fogSlice.buffer()).vkBuffer()).offset(fogSlice.offset()).range(fogSlice.length());
			bufs.get(2).buffer(globalsBuf.vkBuffer()).offset(0L).range(globalsBuf.size());
			bufs.get(3).buffer(meshFrame.buffer).offset(0L).range(VulkanMeshArena.MESH_FRAME_BYTES);
			bufs.get(4).buffer(arena.quadBuf.buffer).offset(0L).range(VK12.VK_WHOLE_SIZE);
			bufs.get(5).buffer(arena.meshletBuf.buffer).offset(0L).range(VK12.VK_WHOLE_SIZE);
			bufs.get(6).buffer(arena.sectionMetaBuf.buffer).offset(0L).range(VK12.VK_WHOLE_SIZE);
			bufs.get(7).buffer(taskShaderMode ? arena.visibleTasksBuf().buffer : arena.visibleMeshletsBuf().buffer)
				.offset(0L).range(VK12.VK_WHOLE_SIZE);
			if (taskShaderMode) {
				bufs.get(8).buffer(cullParams.buffer).offset(0L).range(VulkanMeshArena.CULL_PARAMS_BYTES);
				bufs.get(9).buffer(arena.sectionVisBuf().buffer).offset(0L).range(VK12.VK_WHOLE_SIZE);
			}

			VkDescriptorImageInfo.Buffer imgs = VkDescriptorImageInfo.calloc(2, stack);
			imgs.get(0).sampler(atlasSampler.vkSampler()).imageView(atlas.vkImageView()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
			imgs.get(1).sampler(lightmapSampler.vkSampler()).imageView(lightmap.vkImageView()).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);

			VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(writeCount, stack);
			for (int i = 0; i < 4; i++) {
				VkWriteDescriptorSet w = writes.get(i).sType$Default().dstBinding(i).descriptorCount(1)
					.descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
				MemoryUtil.memPutAddress(w.address() + VkWriteDescriptorSet.PBUFFERINFO, bufs.address(i));
			}
			for (int i = 0; i < 2; i++) {
				VkWriteDescriptorSet w = writes.get(4 + i).sType$Default().dstBinding(4 + i).descriptorCount(1)
					.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
				MemoryUtil.memPutAddress(w.address() + VkWriteDescriptorSet.PIMAGEINFO, imgs.address(i));
			}
			for (int i = 0; i < 4; i++) {
				VkWriteDescriptorSet w = writes.get(6 + i).sType$Default().dstBinding(6 + i).descriptorCount(1)
					.descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
				MemoryUtil.memPutAddress(w.address() + VkWriteDescriptorSet.PBUFFERINFO, bufs.address(4 + i));
			}
			if (taskShaderMode) {
				VkWriteDescriptorSet w = writes.get(10).sType$Default().dstBinding(10).descriptorCount(1)
					.descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
				MemoryUtil.memPutAddress(w.address() + VkWriteDescriptorSet.PBUFFERINFO, bufs.address(8));
				VkWriteDescriptorSet wVis = writes.get(11).sType$Default().dstBinding(11).descriptorCount(1)
					.descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
				MemoryUtil.memPutAddress(wVis.address() + VkWriteDescriptorSet.PBUFFERINFO, bufs.address(9));
			}
			KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, meshPipelineLayout, 0, writes);
		}
	}

	private static void putBufferInfo(long addr, GpuBufferSlice slice) {
		MemoryUtil.memPutLong(addr + VkDescriptorBufferInfo.BUFFER, ((VulkanGpuBuffer) slice.buffer()).vkBuffer());
		MemoryUtil.memPutLong(addr + VkDescriptorBufferInfo.OFFSET, slice.offset());
		MemoryUtil.memPutLong(addr + VkDescriptorBufferInfo.RANGE, slice.length());
	}

	private static void putBufferInfo(long addr, VulkanGpuBuffer buffer) {
		MemoryUtil.memPutLong(addr + VkDescriptorBufferInfo.BUFFER, buffer.vkBuffer());
		MemoryUtil.memPutLong(addr + VkDescriptorBufferInfo.OFFSET, 0L);
		MemoryUtil.memPutLong(addr + VkDescriptorBufferInfo.RANGE, buffer.size());
	}

	/** 8-byte push constant range (two ints) written from the preallocated native slot when available. */
	private void pushConstants(VkCommandBuffer cmd, int stageFlags, int a, int b) {
		if (pushConstAddr != 0L && RenderSystem.isOnRenderThread()) {
			MemoryUtil.memPutInt(pushConstAddr, a);
			MemoryUtil.memPutInt(pushConstAddr + 4L, b);
			VK12.nvkCmdPushConstants(cmd, meshPipelineLayout, stageFlags, 0, 8, pushConstAddr);
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			IntBuffer pc = stack.ints(a, b);
			VK12.vkCmdPushConstants(cmd, meshPipelineLayout, stageFlags, 0, pc);
		}
	}

	/**
	 * Allocates the push-descriptor / push-constant template once. Its layout is identical in
	 * Task+Mesh and compute-fallback mode (fallback just pushes the first 10 writes).
	 */
	private void ensureDescriptorTemplate() {
		if (meshWritesAddr != 0L) {
			return;
		}
		long writesBytes = (long) MESH_WRITES * VkWriteDescriptorSet.SIZEOF;
		long bufBytes = (long) MESH_BUF_INFOS * VkDescriptorBufferInfo.SIZEOF;
		long imgBytes = (long) MESH_IMG_INFOS * VkDescriptorImageInfo.SIZEOF;
		long block = MemoryUtil.nmemCalloc(1L, writesBytes + bufBytes + imgBytes + 8L);
		if (block == 0L) {
			return; // MemoryStack fallback paths stay in use
		}
		long bufs = block + writesBytes;
		long imgs = bufs + bufBytes;

		for (int i = 0; i < MESH_BUF_INFOS; i++) {
			long b = bufs + (long) i * VkDescriptorBufferInfo.SIZEOF;
			long range = i == 3 ? VulkanMeshArena.MESH_FRAME_BYTES
				: i == 8 ? VulkanMeshArena.CULL_PARAMS_BYTES
				: VK12.VK_WHOLE_SIZE; // 0..2 are rewritten per push from their slices
			MemoryUtil.memPutLong(b + VkDescriptorBufferInfo.OFFSET, 0L);
			MemoryUtil.memPutLong(b + VkDescriptorBufferInfo.RANGE, range);
		}
		for (int i = 0; i < MESH_IMG_INFOS; i++) {
			MemoryUtil.memPutInt(imgs + (long) i * VkDescriptorImageInfo.SIZEOF + VkDescriptorImageInfo.IMAGELAYOUT,
				VK12.VK_IMAGE_LAYOUT_GENERAL);
		}
		// Binding -> info: 0..3 UBO -> buf 0..3, 4..5 sampler -> img 0..1, 6..9 SSBO -> buf 4..7, 10 UBO -> buf 8
		for (int binding = 0; binding < MESH_WRITES; binding++) {
			long w = block + (long) binding * VkWriteDescriptorSet.SIZEOF;
			MemoryUtil.memPutInt(w + VkWriteDescriptorSet.STYPE, VK12.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
			MemoryUtil.memPutInt(w + VkWriteDescriptorSet.DSTBINDING, binding);
			MemoryUtil.memPutInt(w + VkWriteDescriptorSet.DESCRIPTORCOUNT, 1);
			if (binding == 4 || binding == 5) {
				MemoryUtil.memPutInt(w + VkWriteDescriptorSet.DESCRIPTORTYPE, VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
				MemoryUtil.memPutAddress(w + VkWriteDescriptorSet.PIMAGEINFO, imgs + (long) (binding - 4) * VkDescriptorImageInfo.SIZEOF);
				continue;
			}
			int bufIdx = binding < 4 ? binding : binding - 2;
			int type = ((binding >= 6 && binding <= 9) || binding == 11)
				? VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
				: VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
			MemoryUtil.memPutInt(w + VkWriteDescriptorSet.DESCRIPTORTYPE, type);
			MemoryUtil.memPutAddress(w + VkWriteDescriptorSet.PBUFFERINFO, bufs + (long) bufIdx * VkDescriptorBufferInfo.SIZEOF);
		}
		meshBufInfosAddr = bufs;
		meshImgInfosAddr = imgs;
		pushConstAddr = imgs + imgBytes;
		meshWritesAddr = block;
	}

	private static @Nullable VulkanEncoderBridge bridgeFor(GpuDevice gpu) {
		// Both versions use a device-owned Vulkan backend encoder. Its command buffer rotates on submit.
		return gpu.createCommandEncoder() instanceof CommandEncoderBackendAccessor access
			&& access.ephemera$backend() instanceof VulkanEncoderBridge bridge ? bridge : null;
	}

	private static float parseAlphaCutout(RenderPipeline pipeline, float fallback) {
		try {
			String val = pipeline.getShaderDefines().values().get("ALPHA_CUTOUT");
			if (val != null) {
				return Float.parseFloat(val);
			}
		} catch (Throwable ignored) {}
		return fallback;
	}

	private static void checkVk(int res, String op) {
		if (res != VK12.VK_SUCCESS) {
			throw new IllegalStateException(op + " failed with VkResult=" + res);
		}
	}

	/** Retires engine resources on the owning device's queue before its encoder is destroyed. */
	public void closeDevice(VulkanDevice closing) {
		if (device != closing) {
			return;
		}
		clearFrame();
		VulkanModernCapabilities.setMeshEngineActive(false);
		VulkanCommandEncoder encoder = closing.createCommandEncoder();
		VkDevice vk = closing.vkDevice();
		VulkanMeshArena retiredArena = arena;
		device = null;
		arena = null;
		if (retiredArena != null) {
			retiredArena.close(encoder);
		}

		long solid = pipelinePolicy.solidPipeline();
		long cutout = pipelinePolicy.cutoutPipeline();
		long compute = computePipeline;
		long meshLayout = meshPipelineLayout;
		long computeLayout = computePipelineLayout;
		long meshSet = meshSetLayout;
		long computeSet = computeSetLayout;
		encoder.queueForDestroy(() -> {
			VK12.vkDestroyPipeline(vk, solid, null);
			VK12.vkDestroyPipeline(vk, cutout, null);
			VK12.vkDestroyPipeline(vk, compute, null);
			VK12.vkDestroyPipelineLayout(vk, meshLayout, null);
			VK12.vkDestroyPipelineLayout(vk, computeLayout, null);
			VK12.vkDestroyDescriptorSetLayout(vk, meshSet, null);
			VK12.vkDestroyDescriptorSetLayout(vk, computeSet, null);
		});
		VK12.vkDestroyShaderModule(vk, taskShaderModule, null);
		VK12.vkDestroyShaderModule(vk, meshShaderModule, null);
		VK12.vkDestroyShaderModule(vk, heldLightMeshShaderModule, null);
		MemoryUtil.nmemFree(meshWritesAddr);

		pipelinePolicy.resetDeviceState();
		pipelineCache = 0L;
		computeSetLayout = 0L;
		computePipelineLayout = 0L;
		computePipeline = 0L;
		meshSetLayout = 0L;
		meshPipelineLayout = 0L;
		taskShaderModule = 0L;
		meshShaderModule = 0L;
		heldLightMeshShaderModule = 0L;
		meshWritesAddr = 0L;
		meshBufInfosAddr = 0L;
		meshImgInfosAddr = 0L;
		pushConstAddr = 0L;
		compiledColorFormat = 0;
		compiledDepthFormat = 0;
		compiledVisualValid = false;
		compiledVisualGateVersion = Integer.MIN_VALUE;
	}

	private void disable(Throwable t) {
		if (!failed) {
			failed = true;
			clearFrame();
			LOGGER.error("Ephemera VK_EXT_mesh_shader terrain engine failed; falling back to regional multi-draw indirect", t);
			VulkanDevice current = device;
			if (current != null) {
				// The fallback path must stay usable even if teardown itself faults (e.g. a device
				// already going away): a double fault here must never escape and crash the frame.
				try {
					closeDevice(current);
				} catch (Throwable t2) {
					LOGGER.warn("Ephemera VK_EXT_mesh_shader teardown failed after fallback", t2);
				}
			}
		}
	}
}
