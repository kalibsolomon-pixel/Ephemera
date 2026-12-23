package com.ephemera.visuals;

import com.ephemera.render.pacing.EphemeraPacerRuntime;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.util.Util;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;

/** What the performance recorder needs from 1.21.11 and 26.1.2. */
final class RecorderGame {
	private RecorderGame() {}

	static boolean menuOpen(Minecraft minecraft) {
		return minecraft.screen != null || minecraft.getOverlay() != null;
	}

	static ToastManager toasts(Minecraft minecraft) {
		return minecraft.getToastManager();
	}

	static int chunks(Minecraft minecraft) {
		return minecraft.levelRenderer.countRenderedSections();
	}

	static SectionRenderDispatcher chunkBuilder(Minecraft minecraft) {
		return minecraft.levelRenderer.getSectionRenderDispatcher();
	}

	static int refreshRate(Minecraft minecraft) {
		return EphemeraPacerRuntime.detectedRefreshRate(minecraft);
	}

	static void open(Path folder) {
		Util.getPlatform().openPath(folder);
	}

	static String graphics() {
		var caps = GL.getCapabilities();
		return GL11C.glGetString(GL11C.GL_RENDERER) + " | " + GL11C.glGetString(GL11C.GL_VERSION) + " | buffer storage "
			+ caps.GL_ARB_buffer_storage + ", direct access " + caps.GL_ARB_direct_state_access;
	}
}
