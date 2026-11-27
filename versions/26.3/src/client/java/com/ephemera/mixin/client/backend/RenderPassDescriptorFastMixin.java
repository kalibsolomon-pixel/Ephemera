package com.ephemera.mixin.client.backend;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.ArrayList;

/**
 * Sizes {@link RenderPassDescriptor.Builder}'s {@code colorAttachments} {@link ArrayList} to
 * initial capacity 1 instead of default capacity (which grows to {@code Object[10]} on the first
 * {@code withColorAttachment()} call) in MC 26.3.
 */
@Mixin(RenderPassDescriptor.Builder.class)
abstract class RenderPassDescriptorFastMixin {
	@Redirect(
		method = "<init>(Ljava/util/function/Supplier;)V",
		at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
	)
	private ArrayList<?> ephemera$sizeOneColorAttachments() {
		return new ArrayList<>(1);
	}
}
