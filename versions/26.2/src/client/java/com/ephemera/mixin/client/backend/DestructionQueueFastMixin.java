package com.ephemera.mixin.client.backend;

import com.mojang.blaze3d.vulkan.DestructionQueue;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Eliminates per-frame {@code ReferenceArrayList} and {@code Consumer} lambda allocations inside
 * {@link DestructionQueue#rotate()} while preserving re-entrancy when {@code destroyCallback}
 * enqueues new items into the newly active slot.
 */
@Mixin(DestructionQueue.class)
abstract class DestructionQueueFastMixin<T> {
	@Shadow @Final private DestructionQueue.Destroyer<T> destroyCallback;
	@Shadow @Final private ReferenceList<ReferenceArrayList<T>> destructionQueues;
	@Shadow private int currentDestructionQueueIndex;

	@Unique private static final int EPHEMERA$MAX_RETAINED_CAP = 256;
	@Unique private ReferenceArrayList<T> ephemera$spare;

	/**
	 * @author Ephemera
	 * @reason Skips allocating a replacement list when the rotated slot is empty and recycles a
	 *         single spare {@code ReferenceArrayList} with an indexed loop when non-empty.
	 */
	@Overwrite
	public boolean rotate() {
		int size = this.destructionQueues.size();
		int idx = this.currentDestructionQueueIndex + 1;
		if (idx >= size) {
			idx = 0;
		}
		this.currentDestructionQueueIndex = idx;

		ReferenceArrayList<T> list = this.destructionQueues.get(idx);
		int count = list.size();
		if (count == 0) {
			return false;
		}
		ReferenceArrayList<T> replacement = this.ephemera$spare;
		if (replacement != null) {
			this.ephemera$spare = null;
		} else {
			replacement = new ReferenceArrayList<>();
		}
		this.destructionQueues.set(idx, replacement);

		DestructionQueue.Destroyer<T> cb = this.destroyCallback;
		cb.begin(count);
		try {
			for (int i = 0; i < count; i++) {
				cb.destroy(list.get(i));
			}
		} finally {
			cb.end();
			list.clear();
			if (this.ephemera$spare == null && list.elements().length <= EPHEMERA$MAX_RETAINED_CAP) {
				this.ephemera$spare = list;
			}
		}
		return true;
	}
}
