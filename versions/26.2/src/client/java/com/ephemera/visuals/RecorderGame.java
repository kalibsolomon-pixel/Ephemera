package com.ephemera.visuals;

import com.ephemera.platform.RenderPlatform;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/** What the performance recorder needs from 26.2 and later. */
final class RecorderGame {
	private RecorderGame() {}

	static boolean menuOpen(Minecraft minecraft) {
		return minecraft.gui.screen() != null || minecraft.gui.overlay() != null;
	}

	static ToastManager toasts(Minecraft minecraft) {
		return minecraft.gui.toastManager();
	}

	static int chunks(Minecraft minecraft) {
		return minecraft.levelExtractor.countRenderedSections();
	}

	static SectionRenderDispatcher chunkBuilder(Minecraft minecraft) {
		return minecraft.levelRenderer.sectionRenderDispatcher();
	}

	static int refreshRate(Minecraft minecraft) {
		return RenderPlatform.refreshRate(minecraft);
	}

	static void open(Path folder) {
		RenderPlatform.openFolder(folder);
	}

	static String graphics() {
		var info = RenderSystem.getDevice().getDeviceInfo();
		return info.name() + " | " + info.vendorName() + " | " + info.driverInfo() + " | "
			+ RenderPlatform.decorateBackendName(info.backendName()) + " | persistent mapping " + info.features().persistentMapping();
	}
}
