package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.SectionFrame;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelRenderer.class)
abstract class ArenaLevelRendererMixin {
	@Shadow @Final private Minecraft minecraft;
	@Shadow @Final private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;
	@Shadow private @Nullable SectionRenderDispatcher sectionRenderDispatcher;

	@Inject(method = "prepareChunkRenders", at = @At("HEAD"), cancellable = true)
	private void ephemera$prepare(Matrix4fc modelView, CallbackInfoReturnable<ChunkSectionsToRender> cir) {
		cir.setReturnValue(SectionFrame.prepare(this.sectionRenderDispatcher, this.visibleSections, modelView,
			this.minecraft.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView()));
	}
}
