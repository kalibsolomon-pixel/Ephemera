package com.ephemera.mixin.client.engine;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.systems.SamplerCache;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Caches {@code RenderSetup.prepareTextures(...)} results on the immutable {@link RenderSetup}
 * instance, validating overlay, lightmap, sampler cache, and live texture view/sampler identity
 * via pointer checks before returning the cached {@code ImmutableList} with zero allocations.
 */
@Mixin(RenderSetup.class)
abstract class RenderSetupFastMixin {
	@Shadow @Final Map<String, ?> textures;
	@Shadow @Final boolean useLightmap;
	@Shadow @Final boolean useOverlay;

	@Unique private List<PreparedRenderType.Texture> ephemera$cachedList;
	@Unique private TextureManager ephemera$cachedTexMgr;
	@Unique private SamplerCache ephemera$cachedSamplerCache;
	@Unique private GpuTextureView ephemera$cachedOverlay;
	@Unique private GpuTextureView ephemera$cachedLightmap;
	// Flattened binding arrays built once on first miss so hits avoid Map.entrySet() iterator allocation.
	@Unique private Identifier[] ephemera$bindingIds;
	@Unique private java.util.function.Supplier<GpuSampler>[] ephemera$bindingSamplers;
	@Unique private GpuTextureView[] ephemera$cachedViews;
	@Unique private GpuSampler[] ephemera$cachedSamplers;
	@Unique private boolean ephemera$flattened;

	@SuppressWarnings("unchecked")
	@WrapMethod(method = "prepareTextures")
	private List<PreparedRenderType.Texture> ephemera$reusePreparedTextures(
		TextureManager textureManager, SamplerCache samplerCache,
		GpuTextureView overlay, GpuTextureView lightmap,
		Operation<List<PreparedRenderType.Texture>> original
	) {
		List<PreparedRenderType.Texture> cached = ephemera$cachedList;
		if (cached != null
			&& textureManager == ephemera$cachedTexMgr
			&& samplerCache == ephemera$cachedSamplerCache
			&& (!useOverlay || overlay == ephemera$cachedOverlay)
			&& (!useLightmap || lightmap == ephemera$cachedLightmap)) {
			Identifier[] ids = ephemera$bindingIds;
			boolean match = true;
			if (ids != null) {
				java.util.function.Supplier<GpuSampler>[] suppliers = ephemera$bindingSamplers;
				GpuTextureView[] views = ephemera$cachedViews;
				GpuSampler[] samplers = ephemera$cachedSamplers;
				for (int i = 0; i < ids.length; i++) {
					AbstractTexture tex = textureManager.getTexture(ids[i]);
					if (tex.getTextureView() != views[i]) {
						match = false;
						break;
					}
					GpuSampler custom = suppliers[i].get();
					GpuSampler resolved = custom != null ? custom : tex.getSampler();
					if (resolved != samplers[i]) {
						match = false;
						break;
					}
				}
			}
			if (match) {
				return cached;
			}
		}

		List<PreparedRenderType.Texture> result = original.call(textureManager, samplerCache, overlay, lightmap);
		if (result == null) {
			return null;
		}
		int n = this.textures.size();
		if (!ephemera$flattened) {
			ephemera$flattened = true;
			if (n > 0) {
				Identifier[] ids = new Identifier[n];
				java.util.function.Supplier<GpuSampler>[] suppliers = new java.util.function.Supplier[n];
				int idx = 0;
				for (Object val : this.textures.values()) {
					if (!(val instanceof RenderSetupTextureBindingAccess access)) {
						ephemera$bindingIds = null;
						return result;
					}
					ids[idx] = access.ephemera$location();
					suppliers[idx] = access.ephemera$sampler();
					idx++;
				}
				ephemera$bindingIds = ids;
				ephemera$bindingSamplers = suppliers;
				ephemera$cachedViews = new GpuTextureView[n];
				ephemera$cachedSamplers = new GpuSampler[n];
			}
		}
		if (n > 0) {
			Identifier[] ids = ephemera$bindingIds;
			if (ids == null) {
				return result;
			}
			int base = (useOverlay ? 1 : 0) + (useLightmap ? 1 : 0);
			if (result.size() < base + n) {
				return result;
			}
			for (int i = 0; i < n; i++) {
				PreparedRenderType.Texture pt = result.get(base + i);
				ephemera$cachedViews[i] = pt.textureView();
				ephemera$cachedSamplers[i] = pt.sampler();
			}
		}
		ephemera$cachedTexMgr = textureManager;
		ephemera$cachedSamplerCache = samplerCache;
		ephemera$cachedOverlay = useOverlay ? overlay : null;
		ephemera$cachedLightmap = useLightmap ? lightmap : null;
		ephemera$cachedList = result;
		return result;
	}
}
