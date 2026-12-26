package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.NameTagDisplayCache;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.network.chat.FormattedText;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Caches {@link Font#width(FormattedText)} for stable nametag components inside
 * {@link SubmitNodeCollection#submitNameTag}, skipping repeated {@code StringSplitter.stringWidth}
 * traversal and visitor allocations on every visible player/mob nametag.
 */
@Mixin(SubmitNodeCollection.class)
abstract class SubmitNodeCollectionNameTagWidthMixin {
	@WrapOperation(
		method = "submitNameTag",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/gui/Font;width(Lnet/minecraft/network/chat/FormattedText;)I"
		)
	)
	private int ephemera$cacheNameTagWidth(Font font, FormattedText text, Operation<Integer> original) {
		int cached = NameTagDisplayCache.lookupWidth(font, text);
		if (cached >= 0) {
			return cached;
		}
		int measured = original.call(font, text);
		NameTagDisplayCache.storeWidth(font, text, measured);
		return measured;
	}
}
