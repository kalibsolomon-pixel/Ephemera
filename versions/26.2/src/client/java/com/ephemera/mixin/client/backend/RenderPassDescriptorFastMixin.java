package com.ephemera.mixin.client.backend;

import com.mojang.blaze3d.systems.RenderPassDescriptor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.ArrayList;

/**
 * Sizes {@link RenderPassDescriptor}'s {@code colorAttachments} {@link ArrayList} lazily:
 * capacity 0 shares the empty backing array until the first {@code withColorAttachment()}, which
 * grows it to exactly {@code Object[1]} (instead of vanilla's {@code Object[10]}), and passes
 * without color attachments allocate no backing array at all. The list stays a plain
 * {@link ArrayList}: it is a public, mutable, caller-owned field with no close hook that backends
 * may read after submission, so pooling it or swapping in a custom {@code List} is not provably safe.
 */
@Mixin(RenderPassDescriptor.class)
abstract class RenderPassDescriptorFastMixin {
	@Redirect(
		method = "<init>(Ljava/util/function/Supplier;)V",
		at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
	)
	private ArrayList<?> ephemera$lazyColorAttachments() {
		return new ArrayList<>(0);
	}
}
