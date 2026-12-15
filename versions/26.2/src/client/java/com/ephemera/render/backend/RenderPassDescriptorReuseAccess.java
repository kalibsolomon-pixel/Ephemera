package com.ephemera.render.backend;

import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

/**
 * Internal bridge on MC 26.2 {@link RenderPassDescriptor} allowing {@code CommandEncoder}'s
 * single-color-attachment {@code createRenderPass} convenience overload to reuse one descriptor and
 * its 1-slot {@code colorAttachments} list across sequential passes without exposing mutable reuse
 * to external {@code RenderPassDescriptor.create(...)} callers.
 */
public interface RenderPassDescriptorReuseAccess {
	void ephemera$resetSingleColor(
		Supplier<String> label,
		RenderPassDescriptor.Attachment<Optional<Vector4fc>> colorAttachment,
		RenderPassDescriptor.@Nullable Attachment<OptionalDouble> depthAttachment,
		RenderPass.RenderArea renderArea
	);
}
