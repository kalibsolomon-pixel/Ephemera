package com.ephemera.mixin.client.engine;

import com.ephemera.startup.StartupWarmup;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.CrashReport;
import org.spongepowered.asm.mixin.Mixin;

/** The rehearsal of a crash report asks Windows about the hardware, which takes half a second. */
@Mixin(CrashReport.class)
abstract class CrashReportPreloadMixin {
	@WrapMethod(method = "preload")
	private static void ephemera$aside(Operation<Void> original) {
		StartupWarmup.aside(original::call);
	}
}
