package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.SectionSprites;
import com.ephemera.render.terrain.VisibleSpriteTracker;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.TranslucencyPointOfView;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Notes the animated textures of a section when it is built (see {@link VisibleSpriteTracker}). */
@Mixin(CompiledSectionMesh.class)
abstract class SectionSpritesMixin implements SectionSprites {
	@Unique private @Nullable Object ephemera$spriteAtlas;
	@Unique private int @Nullable [] ephemera$sprites;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void ephemera$findSprites(TranslucencyPointOfView view, SectionCompiler.Results results, CallbackInfo ci) {
		Object atlas = VisibleSpriteTracker.terrainAtlas();
		if (atlas == null) return;
		this.ephemera$sprites = VisibleSpriteTracker.find(atlas, results.renderedLayers);
		this.ephemera$spriteAtlas = atlas;
	}

	@Override
	public int @Nullable [] ephemera$sprites() {
		return this.ephemera$sprites;
	}

	@Override
	public @Nullable Object ephemera$spriteAtlas() {
		return this.ephemera$spriteAtlas;
	}
}
