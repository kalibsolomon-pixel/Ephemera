package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.ReusableListIterators;
import java.util.Iterator;
import java.util.List;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates per-draw {@code List.iterator()} allocations when binding textures in 26.3
 * {@link PreparedRenderType#draw}.
 */
@Mixin(PreparedRenderType.class)
abstract class PreparedRenderTypeDrawFastMixin {
	@Redirect(
		method = "draw",
		at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;")
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static Iterator ephemera$reuseTextureIterator(List textures) {
		return ReusableListIterators.acquire(textures);
	}
}
