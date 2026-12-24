package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.InternalRenderPass;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** The encoder owns the device, attachment list and finish callback for this private pass. */
@Mixin(RenderPass.class)
abstract class InternalRenderPassMixin implements InternalRenderPass {
	@Shadow @Final private RenderPassBackend backend;
	@Shadow @Final private RenderPass.RenderArea renderArea;
	@Shadow private int pushedDebugGroups;
	@Shadow private boolean isClosed;

	@Override
	public boolean ephemera$reopen(RenderPassBackend next, RenderPass.RenderArea area) {
		if (!isClosed || pushedDebugGroups != 0 || backend != next || renderArea != area) return false;
		isClosed = false;
		return true;
	}
}
