package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.RenderPassDescriptorReuseAccess;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Sizes {@link RenderPassDescriptor}'s {@code colorAttachments} {@link ArrayList} lazily (capacity 0
 * instead of 10) for caller-created descriptors, and implements {@link RenderPassDescriptorReuseAccess}
 * so {@code CommandEncoder}'s single-pass convenience overload can update an encoder-private
 * descriptor in place between non-overlapping passes.
 */
@Mixin(RenderPassDescriptor.class)
abstract class RenderPassDescriptorFastMixin implements RenderPassDescriptorReuseAccess {
	@Mutable
	@Shadow
	private Supplier<String> label;

	@Shadow
	public List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colorAttachments;

	@Shadow
	public RenderPassDescriptor.Attachment<OptionalDouble> depthAttachment;

	@Shadow
	public RenderPass.RenderArea renderArea;

	@Redirect(
		method = "<init>(Ljava/util/function/Supplier;)V",
		at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
	)
	private ArrayList<?> ephemera$lazyColorAttachments() {
		return new ArrayList<>(0);
	}

	@Override
	public void ephemera$resetSingleColor(
		Supplier<String> label,
		RenderPassDescriptor.Attachment<Optional<Vector4fc>> colorAttachment,
		RenderPassDescriptor.@Nullable Attachment<OptionalDouble> depthAttachment,
		RenderPass.RenderArea renderArea
	) {
		this.label = label;
		List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colors = this.colorAttachments;
		if (colors.size() == 1) {
			colors.set(0, colorAttachment);
		} else {
			colors.clear();
			colors.add(colorAttachment);
		}
		this.depthAttachment = depthAttachment;
		this.renderArea = renderArea;
	}
}
