package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.ReusableListIterators;
import java.util.Iterator;
import java.util.List;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates per-frame {@code ArrayList$Itr} allocations when scanning {@code FOG_ENVIRONMENTS}
 * in {@link FogRenderer#computeFogColor} and {@link FogRenderer#setupFog}.
 */
@Mixin(FogRenderer.class)
abstract class FogRendererFastMixin {
	@Redirect(
		method = {"computeFogColor", "setupFog"},
		at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;")
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static Iterator ephemera$reuseFogEnvironmentsIterator(List environments) {
		return ReusableListIterators.acquire(environments);
	}
}
