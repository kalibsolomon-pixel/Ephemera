package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.VisibleSpriteTracker;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Moves only the animated textures that are in sight (see {@link VisibleSpriteTracker}). */
@Mixin(TextureAtlas.class)
abstract class TerrainTextureAtlasMixin extends AbstractTexture {
	@Shadow @Final private Identifier location;
	@Shadow private List<TextureAtlasSprite> sprites;
	@Shadow private List<SpriteContents.AnimationState> animatedTexturesStates;
	@Shadow private int width;
	@Shadow private int height;
	@Shadow private int maxMipLevel;
	@Shadow private GpuTextureView[] mipViews;
	@Unique private final ArrayList<SpriteContents.AnimationState> ephemera$due = new ArrayList<>();

	@Inject(method = "upload", at = @At("RETURN"))
	private void ephemera$index(SpriteLoader.Preparations preparations, CallbackInfo ci) {
		if (VisibleSpriteTracker.tracks(this.location)) VisibleSpriteTracker.uploaded(this.location, this.sprites, this.getTexture(), this.width, this.height);
	}

	@Inject(method = "clearTextureData", at = @At("HEAD"))
	private void ephemera$forget(CallbackInfo ci) {
		if (VisibleSpriteTracker.tracks(this.location)) VisibleSpriteTracker.cleared(this.location);
	}

	@Inject(method = "cycleAnimationFrames", at = @At("HEAD"))
	private void ephemera$beginTick(CallbackInfo ci) {
		if (TextureAtlas.LOCATION_BLOCKS.equals(this.location)) VisibleSpriteTracker.beginTick();
	}

	/** Asks each texture once instead of once per mipmap level. */
	@Inject(method = "uploadAnimationFrames", at = @At("HEAD"), cancellable = true)
	private void ephemera$drawDue(CallbackInfo ci) {
		ci.cancel();
		ArrayList<SpriteContents.AnimationState> due = this.ephemera$due;
		for (int i = 0, size = this.animatedTexturesStates.size(); i < size; i++) {
			SpriteContents.AnimationState state = this.animatedTexturesStates.get(i);
			if (state.needsToDraw()) due.add(state);
		}
		if (due.isEmpty()) return;
		try {
			CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
			for (int mip = 0; mip <= this.maxMipLevel; mip++) {
				try (RenderPass pass = encoder.createRenderPass(() -> "Animate " + this.location, this.mipViews[mip], OptionalInt.empty())) {
					for (int i = 0; i < due.size(); i++) due.get(i).drawToAtlas(pass, due.get(i).getDrawUbo(mip));
				}
			}
		} finally {
			due.clear();
		}
	}
}
