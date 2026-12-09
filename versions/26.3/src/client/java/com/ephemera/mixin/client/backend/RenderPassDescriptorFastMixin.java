package com.ephemera.mixin.client.backend;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.ArrayList;

/**
 * Sizes {@link RenderPassDescriptor.Builder}'s {@code colorAttachments} {@link ArrayList} lazily in
 * MC 26.3: capacity 0 shares the empty backing array until the first
 * {@code withColorAttachment()}, which grows it to exactly {@code Object[1]} (instead of vanilla's
 * {@code Object[10]}), and builders without color attachments allocate no backing array at all.
 * The list stays a plain {@link ArrayList}: a builder may be kept and {@code build()} called again
 * with no release hook, so pooling it is not provably safe.
 */
@Mixin(RenderPassDescriptor.Builder.class)
abstract class RenderPassDescriptorFastMixin {
	@Redirect(
		method = "<init>(Ljava/util/function/Supplier;)V",
		at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
	)
	private ArrayList<?> ephemera$lazyColorAttachments() {
		return new ArrayList<>(0);
	}
}
