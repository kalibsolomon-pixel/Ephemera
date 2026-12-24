# Blaze3D dispatch and native vertex writers

This module targets the unobfuscated Minecraft 26.2 client on Java 25 and Fabric Loader 0.20.1.

## Mixin registration

Add each name below to the client mixin list. Names are relative to `com.ephemera.mixin.client`. Register each `yieldsTo` entry under the mixin's simple name in `EphemeraClientMixinPlugin`. The plugin applies these rules when `modStandDownEnabled` is set.

| Mixin | Config | `yieldsTo` | Target |
| --- | --- | --- | --- |
| `backend.GlCommandEncoderMixin` | `backendGlDispatchCache` | `sodium`, `vulkanmod` | `GlCommandEncoder` |
| `backend.GlRenderPassMixin` | `backendGlDispatchCache` | `sodium`, `vulkanmod` | `GlRenderPass` |
| `backend.GlTextureBindingAccess` | `backendGlDispatchCache` | `sodium`, `vulkanmod` | `GlRenderPass$TextureViewAndSampler` |
| `backend.GlTextureMixin` | `backendGlDispatchCache` | `sodium`, `vulkanmod` | `GlTexture` |
| `backend.FrameBufferCacheMixin` | `backendGlDispatchCache` | `sodium`, `vulkanmod` | `FrameBufferCache` |
| `backend.SeparateVertexArrayCacheMixin` | `backendGlDispatchCache` | `sodium`, `vulkanmod` | `VertexArrayCache$Separate` |
| `backend.MinecraftGlDebugOptionsMixin` | `backendGlNoErrorContext` | `iris`, `oculus`, `vulkanmod` | `Minecraft` |
| `backend.WindowGlNoErrorMixin` | `backendGlNoErrorContext` | `iris`, `oculus`, `vulkanmod` | `Window` |
| `backend.VulkanSubmitRetryMixin` | `backendVulkanModernGpu` or `terrainVulkanMeshShaders` | `vulkanmod` | `VulkanCommandEncoder` on 26.2 and 26.3 |
| `backend.VulkanRenderPassMixin` | `backendVulkanDispatchCache` | `vulkanmod` | `VulkanRenderPass` |
| `backend.VulkanTextureBindingAccess` | `backendVulkanDispatchCache` | `vulkanmod` | `VulkanRenderPass$TextureViewAndSampler` |
| `backend.VulkanBufferViewMixin` | `backendVulkanBufferViewCache` | `vulkanmod` | `VulkanRenderPass` |
| `backend.VulkanDirectBufferMixin` | `backendVulkanBufferViewCache` | `vulkanmod` | `VulkanGpuBuffer$Direct` |
| `fastwrite.BufferBuilderAccess` | Either dispatch cache | `sodium`, `iris`, `oculus`, `vulkanmod`, `immediatelyfast` | `BufferBuilder` |
| `fastwrite.ByteBufferBuilderAccess` | Either dispatch cache | `sodium`, `iris`, `oculus`, `vulkanmod`, `immediatelyfast` | `ByteBufferBuilder` |
| `fastwrite.BufferBuilderFastWriteMixin` | Either dispatch cache | `sodium`, `iris`, `oculus`, `vulkanmod`, `immediatelyfast` | `BufferBuilder` |
| `fastwrite.ModelPartCubeFastWriteMixin` | Either dispatch cache | `sodium`, `iris`, `oculus`, `vulkanmod`, `immediatelyfast` | `ModelPart$Cube` |
| `fastwrite.QuadParticleFastWriteMixin` | Either dispatch cache | `sodium`, `iris`, `oculus`, `vulkanmod`, `immediatelyfast` | `QuadParticleRenderState` |
| `fastwrite.BakedSheetGlyphAccess` | Either dispatch cache | `sodium`, `iris`, `oculus`, `vulkanmod`, `immediatelyfast` | `BakedSheetGlyph` |
| `fastwrite.GlyphEffectAccess` | Either dispatch cache | `sodium`, `iris`, `oculus`, `vulkanmod`, `immediatelyfast` | `BakedSheetGlyph$EffectInstance` |
| `fastwrite.BakedSheetGlyphFastWriteMixin` | Either dispatch cache | `sodium`, `iris`, `oculus`, `vulkanmod`, `immediatelyfast` | `BakedSheetGlyph` |
| `fastwrite.PoseStackPoseAccess` | Either dispatch cache | `sodium`, `iris`, `oculus`, `vulkanmod`, `immediatelyfast` | `PoseStack$Pose` |

“Either dispatch cache” means `backendGlDispatchCache || backendVulkanDispatchCache` at mixin registration. During emission the active vanilla backend selects its own flag when the flags differ. There are no static `init()` hooks for this module. The existing `EphemeraApi` shader service supplies the live external-pack check for GL dispatch.

## Vulkan frame timeouts

On 26.2 and 26.3 the five-second frame retirement wait and the final one-second retry use slices of at most 16 ms. Each slice checks worker errors and the same timeline value. This avoids a single long native sleep after the first missed wakeup. At each budget boundary Ephemera reads the counter again before reporting a timeout. Only confirmed completion lets Minecraft reuse the command pool. A stalled timeline still fails after both budgets. Other waits, fence polls, input pacing and the built-in retry on 26.4 and later are unchanged.

For a local Vulkan compatibility check, `-Dephemera.vulkan.syncPresent=true` puts queue submission, presentation and image acquisition on the render thread. This removes the worker and pre-acquisition overlap and can reduce uncapped throughput.

After eight idle gaps that ended in a park, the Vulkan worker shortens its next idle spin to 20 microseconds. A job arriving during the spin resets the count. The full spin after submission and the existing frame hold still apply.

## State and lifetime

- **Private passes on 26.2.** Immediate draws, model instances and regional terrain batches mark their own labels. An encoder can reopen its private wrapper only with the same backend, render area and reusable descriptor, after the pass closed with balanced debug groups. Foreign mixin hooks disable reuse. Public passes always receive separate wrappers.
- **Line vertices.** The little-endian writer packs each duplicated vertex once and writes the same position, color, normal and width twice. Other byte orders keep the field-by-field writer.

- **OpenGL.** Mip limits are tracked per texture and invalidated when draw setup or command submission observes a disabled cache or an active external shader pack. Draw-buffer state is scoped to a pass and its draw framebuffer. The four-entry framebuffer lookup handles single-color attachment lists and invalidates entries at framebuffer deletion. The `Separate` VAO cache skips the temporary list and map lookup on an identity hit while vanilla still binds the VAO and vertex buffers. Clean UBO entries are skipped in `trySetup` when the program is unchanged and `dirtyUniforms` is empty while preserving sampler/texel-buffer binds. A pass with batched dynamic uniform uploads uses vanilla uniform setters for the rest of that pass.
- **Frame transforms.** World features, camera bobbing, the sky and first-person hands use separate pose stacks for each draw pass. The render thread reuses up to eight stacks across frames. Each starts with an identity pose and normal matrix. An unbalanced stack is discarded. Additional views and off-thread calls get independent stacks. Projection and sky uniform snapshots remain distinct through the end of the frame.
- **Window creation.** The no-error hint is scoped to the vanilla OpenGL window creation call. Minecraft's GL log verbosity must be zero, and synchronous GL logging and render debug labels must be disabled. The hint resets after the call and a failed attempt retries with the normal hint.
- **Native Vulkan.** Pipeline, texture, uniform, vertex, index and scissor state is tracked per pass. Canonical uniform/sampler names use flat slot arrays (`VulkanDescriptorBindings`) and precompiled `VulkanDescriptorPlan` per `VulkanBindGroupLayout` to push descriptors with contiguous stack allocations and zero per-draw `HashMap.get` lookups. Vanilla descriptor validation remains in use in IDE validation mode. Vertex bindings track the first 16 slots. The buffer-view cache owns up to 16 views per live `VulkanGpuBuffer.Direct`. The buffer object supplies the handle identity, and entries match the full-width offset and range and the Vulkan format. Uncached views retain vanilla's deferred destruction. Closing a direct buffer uses vanilla's destruction queue, where Ephemera destroys its views immediately before the buffer's native allocation.
- **Native vertex writers.** One-pass direct native-memory emission (no intermediate `Scratch` arrays or `ThreadLocal` lookups). The exact vanilla format object, topology, stride, per-element formats, offsets and mask must match. Each baked (`putBakedQuad` and `putBlockBakedQuad`), particle, glyph or glyph-effect quad reserves one four-vertex span. A vanilla cuboid reserves one span for up to six faces, transforms the 8 unique corners in faces 0–1, and copies matching corner floats directly in native memory for side faces 2–5. Entity normals inline `Matrix3f` transform using `PoseStack.Pose.trustedNormals` and preserve the fourth byte, which vanilla leaves alone. The writers support `BLOCK`, `ENTITY` and `POSITION_TEX_COLOR_NORMAL` for baked quads and cuboids, `PARTICLE` for particles, and `POSITION_TEX_COLOR`, `POSITION_TEX_LIGHTMAP_COLOR` and `POSITION_COLOR_TEX_LIGHTMAP` for glyphs. Wrapped consumers, other topologies, unknown formats and incomplete builders use vanilla emission.

## Vulkan presentation and low latency by vendor

| | NVIDIA | AMD (Windows) |
| --- | --- | --- |
| Low latency (`backendVulkanLowLatency`) | Driver-native NVIDIA Reflex through `VK_NV_low_latency2` + `VK_KHR_present_id` (`VulkanNativeLowLatency`). Reflex = Reflex On, Ultra = Reflex On + Boost. Runs on every frame, including VSync, G-SYNC, and FPS-capped frames. | Ephemera's emulated Reflex (`VulkanReflexController`, GPU timestamps) or Ultra 1-frame-in-flight; uncapped, non-VSync frames only. |
| Tear-free uncapped (`backendVulkanMailboxUncapped`) | `MAILBOX` (driver exposes it): full uncapped FPS, latest frame per refresh. | When `MAILBOX` is unavailable, `FIFO_LATEST_READY` can run freely or block on image acquisition. |
| VSync | `FIFO` upgraded to `FIFO_LATEST_READY` where the driver exposes it. | Same. |
| Borderless (`borderlessFlipOptimization`) | Exact-size window + `VK_FULL_SCREEN_EXCLUSIVE_DISALLOWED_EXT` for independent flip / VRR. Needs the driver's "Vulkan/OpenGL present method" on Auto or "Prefer layered on DXGI swapchain", and "G-SYNC for windowed and full screen" for VRR. | Same; FreeSync works in independent flip. |

With VSync off and Unlimited selected, FIFO Latest Ready enables emulated Reflex once sustained
fast frames allow asynchronous presentation. An isolated slow render can keep that overlap for
one frame if image acquisition did not block. A second slow frame restores synchronous acquisition.

The native path is probed at device creation (rolled back with the other optional extensions if `vkCreateDevice`
fails), the swapchain is created latency-enabled (retried without it if the driver refuses), and any failed sleep,
mode change, or a sleep that does not signal within 1 s disables it for the session so the emulation takes over.
Each Reflex frame carries one id: `vkLatencySleepNV` before input polling, SIMULATION/INPUT markers, SIMULATION_END +
RENDERSUBMIT_START at the first command buffer, RENDERSUBMIT_END at submit, and PRESENT markers plus `VkPresentIdKHR`
on whichever thread presents (async presenter or vanilla `present()`). `-Dephemera.vulkan.nvLowLatency=false` turns
it off. Diagnostics shows the active path under "Low Latency".
