package com.ephemera.render.gui;

import com.mojang.blaze3d.systems.GpuDevice;
import net.minecraft.client.gui.render.TextureSetup;

/** Exposes GPU liveness and staging-pool fencing for retained static-frame GUI replay. */
public interface StagedVertexBufferRetainAccess {
	boolean ephemera$hasLiveUploadedBuffer();
	void ephemera$endStagingFrame();

	interface PoolEndFrame {
		void ephemera$endFrame(GpuDevice device);
	}

	interface DrawAccess {
		TextureSetup ephemera$textureSetup();
	}
}
