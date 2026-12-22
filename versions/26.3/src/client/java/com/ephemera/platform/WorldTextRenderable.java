package com.ephemera.platform;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.gui.font.TextRenderable;

/** Text that is only drawn in the world, so the parts for menus stay unused. */
public abstract class WorldTextRenderable implements TextRenderable {
	@Override
	public GpuTextureView textureView() {
		throw new UnsupportedOperationException();
	}

	@Override
	public RenderPipeline guiPipeline() {
		throw new UnsupportedOperationException();
	}

	@Override
	public float left() {
		return 0f;
	}

	@Override
	public float top() {
		return 0f;
	}

	@Override
	public float right() {
		return 0f;
	}

	@Override
	public float bottom() {
		return 0f;
	}
}
