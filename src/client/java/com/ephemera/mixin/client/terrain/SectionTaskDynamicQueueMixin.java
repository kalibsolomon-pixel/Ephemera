package com.ephemera.mixin.client.terrain;

import com.ephemera.core.terrain.SectionTaskQueue;
import com.ephemera.core.terrain.UploadPriority;
import com.ephemera.render.terrain.SectionTaskState;
import com.ephemera.render.terrain.TerrainUploadQueue;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.SectionTask;
import net.minecraft.client.renderer.chunk.SectionTaskDynamicQueue;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

@Mixin(SectionTaskDynamicQueue.class)
abstract class SectionTaskDynamicQueueMixin {
	@Unique private final SectionTaskQueue<SectionTask> ephemera$queue = new SectionTaskQueue<>(new SectionTask[32]);
	@Unique private final UploadPriority ephemera$priority = new UploadPriority();

	/** @author Ephemera
	 * @reason Capture the origin before rotating storage can recycle the slot. */
	@Overwrite
	public synchronized void add(SectionTask task) {
		var origin = task.getRenderOrigin();
		ephemera$queue.add(task, origin.getX(), origin.getY(), origin.getZ(), SectionPos.asLong(origin),
			task.isRecompile(), System.nanoTime());
	}

	/** @author Ephemera
	 * @reason Rank using a single consistent camera snapshot. */
	@Overwrite
	public synchronized SectionTask poll(Vec3 camera) {
		if (ephemera$queue.size() == 0) return null;
		TerrainUploadQueue.beginBuild(ephemera$priority, camera);
		return ephemera$queue.poll(ephemera$priority, task -> task instanceof SectionTaskState state && state.ephemera$inactive());
	}

	/** @author Ephemera
	 * @reason The dense queue is authoritative. */
	@Overwrite
	public synchronized int size() { return ephemera$queue.size(); }

	/** @author Ephemera
	 * @reason Retire all remaining tasks through their original callbacks. */
	@Overwrite
	public synchronized void clear() { ephemera$queue.clear(SectionTask::cancel); }
}
