package com.ephemera.mixin.client.engine;

import com.google.common.collect.ImmutableList;
import com.mojang.blaze3d.systems.SamplerCache;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Caches {@code RenderSetup.prepareTextures(...)} results on the immutable {@link RenderSetup}
 * instance, validating overlay, lightmap, sampler cache, and live texture view/sampler identity
 * via pointer checks before returning the cached {@code ImmutableList} with zero allocations
 * (including zero {@code @WrapMethod} {@code Operation} closure allocations).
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
	// Flattened binding arrays built once on first miss so hits and misses avoid Map.entrySet() iterators.
	@Unique private String[] ephemera$bindingNames;
	@Unique private Identifier[] ephemera$bindingIds;
	@Unique private java.util.function.Supplier<GpuSampler>[] ephemera$bindingSamplers;
	@Unique private GpuTextureView[] ephemera$cachedViews;
	@Unique private GpuSampler[] ephemera$cachedSamplers;
	@Unique private boolean ephemera$flattened;

	/**
	 * @author Ephemera
	 * @reason Eliminates per-call {@code @WrapMethod} closure, {@code ImmutableList.Builder},
	 *         {@code PreparedRenderType.Texture}, and {@code Map.entrySet} iterator allocations on
	 *         {@code RenderType.prepare()} cache hits while preserving exact vanilla miss output.
	 */
	@SuppressWarnings("unchecked")
	@Overwrite
	public List<PreparedRenderType.Texture> prepareTextures(
		TextureManager textureManager,
		SamplerCache samplerCache,
		GpuTextureView overlay,
		GpuTextureView lightmap
	) {
		if (this.textures.isEmpty() && !this.useOverlay && !this.useLightmap) {
			return List.of();
		}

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

		int n = this.textures.size();
		if (!ephemera$flattened) {
			ephemera$flattened = true;
			if (n > 0) {
				String[] names = new String[n];
				Identifier[] ids = new Identifier[n];
				java.util.function.Supplier<GpuSampler>[] suppliers = new java.util.function.Supplier[n];
				int idx = 0;
				boolean ok = true;
				for (Map.Entry<String, ?> entry : this.textures.entrySet()) {
					Object val = entry.getValue();
					if (!(val instanceof RenderSetupTextureBindingAccess access)) {
						ok = false;
						break;
					}
					names[idx] = entry.getKey();
					ids[idx] = access.ephemera$location();
					suppliers[idx] = access.ephemera$sampler();
					idx++;
				}
				if (ok) {
					ephemera$bindingNames = names;
					ephemera$bindingIds = ids;
					ephemera$bindingSamplers = suppliers;
					ephemera$cachedViews = new GpuTextureView[n];
					ephemera$cachedSamplers = new GpuSampler[n];
				}
			}
		}

		ImmutableList.Builder<PreparedRenderType.Texture> builder = ImmutableList.builderWithExpectedSize(n + 2);
		if (this.useOverlay) {
			builder.add(new PreparedRenderType.Texture("Sampler1", overlay, samplerCache.getClampToEdge(FilterMode.LINEAR)));
		}
		if (this.useLightmap) {
			builder.add(new PreparedRenderType.Texture("Sampler2", lightmap, samplerCache.getClampToEdge(FilterMode.LINEAR)));
		}

		Identifier[] ids = ephemera$bindingIds;
		if (n > 0 && ids != null) {
			String[] names = ephemera$bindingNames;
			java.util.function.Supplier<GpuSampler>[] suppliers = ephemera$bindingSamplers;
			GpuTextureView[] views = ephemera$cachedViews;
			GpuSampler[] samplers = ephemera$cachedSamplers;
			for (int i = 0; i < n; i++) {
				AbstractTexture tex = textureManager.getTexture(ids[i]);
				GpuTextureView view = tex.getTextureView();
				GpuSampler custom = suppliers[i].get();
				GpuSampler sampler = custom != null ? custom : tex.getSampler();
				views[i] = view;
				samplers[i] = sampler;
				builder.add(new PreparedRenderType.Texture(names[i], view, sampler));
			}
		} else if (n > 0) {
			for (Map.Entry<String, ?> entry : this.textures.entrySet()) {
				Object raw = entry.getValue();
				Identifier loc;
				Supplier<GpuSampler> samplerSup;
				if (raw instanceof RenderSetupTextureBindingAccess access) {
					loc = access.ephemera$location();
					samplerSup = access.ephemera$sampler();
				} else {
					try {
						Method locMethod = raw.getClass().getDeclaredMethod("location");
						Method sampMethod = raw.getClass().getDeclaredMethod("sampler");
						locMethod.setAccessible(true);
						sampMethod.setAccessible(true);
						loc = (Identifier) locMethod.invoke(raw);
						samplerSup = (Supplier<GpuSampler>) sampMethod.invoke(raw);
					} catch (ReflectiveOperationException e) {
						throw new IllegalStateException("Unsupported RenderSetup texture binding: " + raw.getClass().getName(), e);
					}
				}
				AbstractTexture tex = textureManager.getTexture(loc);
				GpuSampler custom = samplerSup.get();
				builder.add(new PreparedRenderType.Texture(
					entry.getKey(), tex.getTextureView(), custom != null ? custom : tex.getSampler()));
			}
		}

		List<PreparedRenderType.Texture> result = builder.build();
		if (n == 0 || ids != null) {
			ephemera$cachedTexMgr = textureManager;
			ephemera$cachedSamplerCache = samplerCache;
			ephemera$cachedOverlay = useOverlay ? overlay : null;
			ephemera$cachedLightmap = useLightmap ? lightmap : null;
			ephemera$cachedList = result;
		}
		return result;
	}
}
