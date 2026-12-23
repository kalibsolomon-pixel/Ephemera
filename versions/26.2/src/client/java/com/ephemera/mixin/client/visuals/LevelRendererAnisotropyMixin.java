package com.ephemera.mixin.client.visuals;

import com.ephemera.visuals.AnisotropyService;
import com.ephemera.visuals.TerrainFilterPreview;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.OptionsRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Chunk layers sample the block atlas through {@code LevelRenderer.chunkLayerSampler}, not the
 * atlas's own sampler, so Crisp Mipmaps raises that sampler's anisotropy where vanilla creates it
 * at the top of the main pass. Live changes reuse vanilla's own reset path (the one its texture
 * filtering option takes), which closes the previous sampler before creating the next, so no
 * sampler is closed while a pass may still bind it and none leaks. Both hooks fail soft when a
 * terrain-replacing mod reshapes the main pass; the atlas sampler path still applies then.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererAnisotropyMixin implements TerrainFilterPreview.Access {
	@Unique private final TerrainFilterPreview ephemera$filter = new TerrainFilterPreview();

	@Override
	public TerrainFilterPreview ephemera$terrainFilterPreview() {
		return ephemera$filter;
	}

	@Shadow
	@Final
	private OptionsRenderState optionsRenderState;

	@ModifyExpressionValue(
		method = "lambda$addMainPass$0",
		at = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/state/level/LevelRenderState;shouldResetChunkLayerSampler:Z"),
		require = 0
	)
	private boolean ephemera$resetForAnisotropy(boolean reset) {
		boolean refresh = AnisotropyService.consumeTerrainSamplerReset();
		if (reset || ephemera$filter.needsReset()) return true;
		// Closing settings or undoing unrelated changes also refreshes the atlas.
		// Only replace a live terrain sampler if the effective level changed.
		if (!refresh) return false;
		int base = ephemera$filter.minecraftLevel();
		return ephemera$filter.enhancedLevel() != AnisotropyService.terrainAnisotropy(base,
			optionsRenderState.textureFiltering == TextureFilteringMethod.RGSS);
	}

	@ModifyArg(
		method = "lambda$addMainPass$0",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/GpuDevice;createSampler(Lcom/mojang/blaze3d/textures/AddressMode;Lcom/mojang/blaze3d/textures/AddressMode;Lcom/mojang/blaze3d/textures/FilterMode;Lcom/mojang/blaze3d/textures/FilterMode;ILjava/util/OptionalDouble;)Lcom/mojang/blaze3d/textures/GpuSampler;"),
		index = 4,
		require = 0
	)
	private int ephemera$terrainAnisotropy(int vanillaAnisotropy) {
		int enhanced = AnisotropyService.terrainAnisotropy(vanillaAnisotropy,
			optionsRenderState.textureFiltering == TextureFilteringMethod.RGSS);
		int level = ephemera$filter.select(vanillaAnisotropy, enhanced);
		AnisotropyService.terrainSamplerCreated(level);
		return level;
	}
}
