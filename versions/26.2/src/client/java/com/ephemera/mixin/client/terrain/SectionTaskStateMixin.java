package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.SectionTaskState;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.SectionTask;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(SectionTask.class)
abstract class SectionTaskStateMixin implements SectionTaskState {
	@Shadow @Final protected AtomicBoolean isCancelled;
	@Shadow @Final protected AtomicBoolean isCompleted;

	@Override
	public boolean ephemera$inactive() {
		return isCancelled.get() || isCompleted.get();
	}
}
