package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.HudDraw;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.gui.render.TextureSetup;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(targets = "net.minecraft.client.gui.render.GuiRenderer$Draw")
abstract class HudDrawMixin implements HudDraw {
	@Shadow @Final private GpuBuffer vertexBuffer;
	@Shadow @Final private TextureSetup textureSetup;

	@Override
	public boolean ephemera$usable() {
		return !this.vertexBuffer.isClosed() && ephemera$open(this.textureSetup.texure0())
			&& ephemera$open(this.textureSetup.texure1()) && ephemera$open(this.textureSetup.texure2());
	}

	@Unique
	private static boolean ephemera$open(GpuTextureView view) {
		return view == null || !view.isClosed() && !view.texture().isClosed();
	}
}
