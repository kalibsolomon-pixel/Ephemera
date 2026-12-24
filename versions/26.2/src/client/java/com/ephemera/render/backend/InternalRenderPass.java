package com.ephemera.render.backend;

import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import java.util.function.Supplier;

/** Only for Ephemera draws which never publish or retain their pass after close. */
public interface InternalRenderPass {
	interface Label extends Supplier<String> {}

	boolean ephemera$reopen(RenderPassBackend backend, RenderPass.RenderArea area);
}
