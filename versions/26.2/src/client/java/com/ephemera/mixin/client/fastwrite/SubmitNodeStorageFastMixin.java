package com.ephemera.mixin.client.fastwrite;

import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Eliminates per-call capturing lambdas, {@code Int2ObjectAVLTreeMap$ValueIterator} churn, and
 * per-frame {@link SubmitNodeCollection} + 16-phase rebuild allocations in MC 26.2's
 * {@link SubmitNodeStorage} (matching the 26.3 versioned mixin).
 */
@Mixin(SubmitNodeStorage.class)
abstract class SubmitNodeStorageFastMixin {
	@Unique private static final int EPHEMERA$MAX_POOLED_COLLECTIONS = 8;

	@Shadow @Final private Int2ObjectAVLTreeMap<SubmitNodeCollection> submitsPerOrder;

	@Unique private final SubmitNodeCollection[] ephemera$collectionPool =
		new SubmitNodeCollection[EPHEMERA$MAX_POOLED_COLLECTIONS];
	@Unique private int ephemera$poolSize;

	/**
	 * @author Ephemera
	 * @reason Replaces {@code computeIfAbsent} with a zero-allocation {@code get}-then-recycle-or-new
	 *         lookup, eliminating capturing lambda and {@code SubmitNodeCollection} allocations.
	 */
	@Overwrite
	public SubmitNodeCollection order(int order) {
		SubmitNodeCollection existing = this.submitsPerOrder.get(order);
		if (existing != null) {
			return existing;
		}
		SubmitNodeCollection created;
		if (this.ephemera$poolSize > 0) {
			int idx = --this.ephemera$poolSize;
			created = this.ephemera$collectionPool[idx];
			this.ephemera$collectionPool[idx] = null;
		} else {
			created = new SubmitNodeCollection();
		}
		this.submitsPerOrder.put(order, created);
		return created;
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates {@code removeIf} capturing {@code Predicate} lambda, single-order map
	 *         iterator, and inner phase-list iterator allocations while recycling emptied
	 *         {@code SubmitNodeCollection} instances for subsequent frames.
	 */
	@Overwrite
	public void drainPhases(Consumer<FeatureRenderPhase<?>> consumer) {
		int size = this.submitsPerOrder.size();
		if (size == 0) {
			return;
		}
		if (size == 1) {
			int key = this.submitsPerOrder.firstIntKey();
			SubmitNodeCollection collection = this.submitsPerOrder.get(key);
			if (ephemera$drainCollection(collection, consumer)) {
				this.submitsPerOrder.remove(key);
				if (this.ephemera$poolSize < EPHEMERA$MAX_POOLED_COLLECTIONS) {
					this.ephemera$collectionPool[this.ephemera$poolSize++] = collection;
				}
			}
			return;
		}
		ObjectIterator<SubmitNodeCollection> it = this.submitsPerOrder.values().iterator();
		while (it.hasNext()) {
			SubmitNodeCollection collection = it.next();
			if (ephemera$drainCollection(collection, consumer)) {
				it.remove();
				if (this.ephemera$poolSize < EPHEMERA$MAX_POOLED_COLLECTIONS) {
					this.ephemera$collectionPool[this.ephemera$poolSize++] = collection;
				}
			}
		}
	}

	@Unique
	private static boolean ephemera$drainCollection(
		SubmitNodeCollection collection,
		Consumer<FeatureRenderPhase<?>> consumer
	) {
		List<FeatureRenderPhase<?>> phases = collection.allPhases();
		boolean allEmpty = true;
		for (int i = 0, n = phases.size(); i < n; i++) {
			FeatureRenderPhase<?> phase = phases.get(i);
			if (!phase.isEmpty()) {
				consumer.accept(phase);
				allEmpty = false;
			}
		}
		return allEmpty;
	}
}
