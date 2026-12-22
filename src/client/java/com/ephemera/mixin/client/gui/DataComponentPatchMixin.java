package com.ephemera.mixin.client.gui;

import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.core.component.DataComponentPatch;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(DataComponentPatch.class)
abstract class DataComponentPatchMixin {
	// PatchedDataComponentMap.get delegates here. Vanilla interprets null as absent and
	// decodes removals itself (Optional.empty in 26.2, Removed in later versions).
	@Redirect(method = "getFromPatchAndPrototype", at = @At(value = "INVOKE",
		target = "Lit/unimi/dsi/fastutil/objects/Reference2ObjectMap;get(Ljava/lang/Object;)Ljava/lang/Object;"),
		require = 0, allow = 1)
	private static Object ephemera$lookup(Reference2ObjectMap<?, ?> patch, Object key) {
		return patch.isEmpty() ? patch.defaultReturnValue() : patch.get(key);
	}
}
