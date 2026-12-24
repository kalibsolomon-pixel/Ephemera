package com.ephemera.mixin.client.fastwrite;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.feature.submit.BatchableSubmit;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates per-frame {@code HashMap$ValueIterator} allocations in
 * {@code SimpleFeatureRenderPhase$FeatureSubmits.isEmpty()} and {@code clear()} (~14.5 MB / 8 s)
 * by tracking a dirty flag and a parallel key/list index alongside {@code batches}.
 * Shared across MC 26.2 and MC 26.3.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.phase.SimpleFeatureRenderPhase$FeatureSubmits")
abstract class SimpleFeatureRenderPhaseSubmitsFastMixin {
	@Shadow @Final private List<SubmitNode> unbatched;
	@Shadow @Final private Map<Object, List<SubmitNode>> batches;

	@Unique private boolean ephemera$hasBatched;
	@Unique private ArrayList<Object> ephemera$batchKeys;
	@Unique private ArrayList<List<SubmitNode>> ephemera$batchLists;
	@Unique @SuppressWarnings("unchecked")
	private final ArrayList<SubmitNode>[] ephemera$recycledBatchLists = new ArrayList[8];
	@Unique private int ephemera$recycledCount;
	@Unique private int ephemera$batchInitialCap = 64;

	@Redirect(
		method = "<init>",
		at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
	)
	private static ArrayList<SubmitNode> ephemera$presizeUnbatchedList() {
		return new ArrayList<>(64);
	}

	/**
	 * @author Ephemera
	 * @reason Tracks batched writes in O(1) without computeIfAbsent lambda or HashMap$ValueIterator scans.
	 */
	@Overwrite
	public void add(SubmitNode submit) {
		Object key = submit instanceof BatchableSubmit batchable ? batchable.batchKey() : null;
		if (key == null) {
			this.unbatched.add(submit);
			return;
		}
		this.ephemera$hasBatched = true;
		List<SubmitNode> list = this.batches.get(key);
		if (list == null) {
			if (this.ephemera$recycledCount > 0) {
				list = this.ephemera$recycledBatchLists[--this.ephemera$recycledCount];
				this.ephemera$recycledBatchLists[this.ephemera$recycledCount] = null;
			} else {
				list = new ArrayList<>(this.ephemera$batchInitialCap);
			}
			this.batches.put(key, list);
			if (this.ephemera$batchKeys == null) {
				this.ephemera$batchKeys = new ArrayList<>(4);
				this.ephemera$batchLists = new ArrayList<>(4);
			}
			this.ephemera$batchKeys.add(key);
			this.ephemera$batchLists.add(list);
		}
		list.add(submit);
	}

	/**
	 * @author Ephemera
	 * @reason O(1) emptiness check avoiding HashMap$ValueIterator allocation on every feature type.
	 */
	@Overwrite
	public boolean isEmpty() {
		return !this.ephemera$hasBatched && this.unbatched.isEmpty();
	}

	/**
	 * @author Ephemera
	 * @reason Indexed clear preserving exact 1-frame empty-batch eviction without HashMap$ValueIterator.
	 */
	@Overwrite
	public void clear() {
		if (!this.unbatched.isEmpty()) {
			this.unbatched.clear();
		}
		this.ephemera$hasBatched = false;
		ArrayList<Object> keys = this.ephemera$batchKeys;
		if (keys == null || keys.isEmpty()) {
			if (!this.batches.isEmpty()) {
				this.batches.clear();
			}
			return;
		}
		ArrayList<List<SubmitNode>> lists = this.ephemera$batchLists;
		for (int i = keys.size() - 1; i >= 0; i--) {
			List<SubmitNode> list = lists.get(i);
			if (list.isEmpty()) {
				this.batches.remove(keys.get(i));
				if (list instanceof ArrayList<SubmitNode> al && this.ephemera$recycledCount < 8) {
					this.ephemera$recycledBatchLists[this.ephemera$recycledCount++] = al;
				}
				int last = keys.size() - 1;
				if (i != last) {
					keys.set(i, keys.get(last));
					lists.set(i, lists.get(last));
				}
				keys.remove(last);
				lists.remove(last);
			} else {
				int sz = list.size();
				if (sz > this.ephemera$batchInitialCap && sz <= 512) {
					this.ephemera$batchInitialCap = sz;
				}
				list.clear();
			}
		}
	}
}
