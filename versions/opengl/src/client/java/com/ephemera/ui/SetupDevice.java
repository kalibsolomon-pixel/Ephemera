package com.ephemera.ui;

import com.ephemera.core.tuning.PcProfile;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;

/** The PC this game runs on, for the automatic setups. */
final class SetupDevice {
	private SetupDevice() {}

	static PcProfile profile() {
		var device = RenderSystem.tryGetDevice();
		return PcProfile.of(device == null ? null : device.getRenderer(), device == null ? null : device.getVendor(),
			Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory() >> 20, refreshRate());
	}

	static int refreshRate() {
		return EphemeraPacerRuntime.detectedRefreshRate(Minecraft.getInstance());
	}
}
