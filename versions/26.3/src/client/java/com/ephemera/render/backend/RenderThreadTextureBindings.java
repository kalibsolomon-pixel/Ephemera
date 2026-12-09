package com.ephemera.render.backend;

import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.util.TextureViewAndSampler;

/**
 * Shared 26.3 render-thread cache of immutable {@link TextureViewAndSampler} records: a
 * {@code FrontendRenderPass.setUniform(name, view, sampler)} cache hit reuses the previously
 * allocated record instead of allocating a fresh one, mirroring the MC 26.2 GlRenderPassPool
 * texture-binding cache. Bounded at 256 records; closed views/samplers are evicted lazily by
 * miss scans, and {@link TextureBindingCache#clear()} remains available for bulk drops.
 */
public final class RenderThreadTextureBindings {
	public static final TextureBindingCache INSTANCE = new TextureBindingCache(
		view -> ((GpuTextureView) view).isClosed(),
		sampler -> ((GpuSampler) sampler).isClosed(),
		(view, sampler) -> new TextureViewAndSampler((GpuTextureView) view, (GpuSampler) sampler)
	);

	private RenderThreadTextureBindings() {}
}
