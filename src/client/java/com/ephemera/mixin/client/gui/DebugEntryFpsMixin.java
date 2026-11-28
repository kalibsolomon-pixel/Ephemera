package com.ephemera.mixin.client.gui;

import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.Locale;
import net.minecraft.client.gui.components.debug.DebugEntryFps;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Displays Ephemera's configured extended FPS cap ({@code 260..1000}) in the F3 FPS line instead
 * of vanilla's {@code T: inf} whenever vanilla's tracker is unthrottled ({@code 260}).
 */
@Mixin(DebugEntryFps.class)
abstract class DebugEntryFpsMixin {
	@WrapOperation(
		method = "display",
		at = @At(
			value = "INVOKE",
			target = "Ljava/lang/String;format(Ljava/util/Locale;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;"
		)
	)
	private String ephemera$showExtendedFpsLimit(Locale locale, String format, Object[] args,
												 Operation<String> original) {
		if (args != null && args.length >= 2 && "inf".equals(args[1])) {
			int ext = EphemeraPacerRuntime.effectiveExtendedLimitForDebug();
			if (ext > 0) {
				args[1] = ext;
			}
		}
		return original.call(locale, format, args);
	}
}
