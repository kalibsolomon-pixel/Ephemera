package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.LightNotifications;
import com.ephemera.engine.common.FastLightUpdateTarget;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates FastUtil {@code Long.valueOf} boxing on both {@code toRemove} passes inside
 * {@link LayerLightSectionStorage#markNewInconsistencies} (~2.6 MB / 6 s in chunk rebuild bursts)
 * by iterating with primitive {@link LongIterator#nextLong()}.
 */
@Mixin(LayerLightSectionStorage.class)
abstract class LayerLightSectionStorageFastMixin<M extends DataLayerStorageMap<M>> {
	@Shadow @Final protected LightLayer layer;
	@Shadow @Final protected LightChunkGetter chunkSource;
	@Shadow protected volatile M visibleSectionData;
	@Shadow @Final protected M updatingSectionData;
	@Shadow @Final protected LongSet changedSections;
	@Shadow @Final protected LongSet sectionsAffectedByLightUpdates;
	@Shadow @Final protected Long2ObjectMap<DataLayer> queuedSections;
	@Shadow @Final private LongSet columnsToRetainQueuedDataFor;
	@Shadow @Final private LongSet toRemove;
	@Shadow protected volatile boolean hasInconsistencies;

	@Unique private final LongOpenHashSet ephemera$setUp = new LongOpenHashSet();

	@Shadow protected abstract boolean lightOnInSection(long sectionPos);
	@Shadow protected abstract boolean storingLightForSection(long sectionPos);
	@Shadow protected abstract void onNodeRemoved(long sectionPos);

	/**
	 * @author Ephemera
	 * @reason Uses primitive {@code LongIterator.nextLong()} instead of boxed {@code for (long : LongSet)}
	 *         while preserving exact vanilla light section removal and queue-application semantics.
	 */
	@Overwrite
	protected void markNewInconsistencies(LightEngine<M, ?> engine) {
		if (!this.hasInconsistencies) {
			return;
		}
		this.hasInconsistencies = false;
		if (!this.toRemove.isEmpty()) {
			LongIterator removeIt = this.toRemove.iterator();
			while (removeIt.hasNext()) {
				long pos = removeIt.nextLong();
				DataLayer queued = this.queuedSections.remove(pos);
				DataLayer existing = this.updatingSectionData.removeLayer(pos);
				if (this.columnsToRetainQueuedDataFor.contains(SectionPos.getZeroNode(pos))) {
					if (queued != null) {
						this.queuedSections.put(pos, queued);
					} else if (existing != null) {
						this.queuedSections.put(pos, existing);
					}
				}
			}
			this.updatingSectionData.clearCache();
			LongIterator notifyIt = this.toRemove.iterator();
			while (notifyIt.hasNext()) {
				long pos = notifyIt.nextLong();
				this.onNodeRemoved(pos);
				this.changedSections.add(pos);
			}
			this.toRemove.clear();
		} else {
			this.updatingSectionData.clearCache();
		}
		if (!this.queuedSections.isEmpty()) {
			ObjectIterator<Long2ObjectMap.Entry<DataLayer>> queuedIt = Long2ObjectMaps.fastIterator(this.queuedSections);
			while (queuedIt.hasNext()) {
				Long2ObjectMap.Entry<DataLayer> entry = queuedIt.next();
				long pos = entry.getLongKey();
				if (!this.storingLightForSection(pos)) {
					continue;
				}
				DataLayer layer = entry.getValue();
				if (this.updatingSectionData.getLayer(pos) != layer) {
					this.updatingSectionData.setLayer(pos, layer);
					this.changedSections.add(pos);
				}
				queuedIt.remove();
			}
		}
		this.updatingSectionData.clearCache();
	}

	/**
	 * @author Ephemera
	 * @reason Forwards light-affected section coordinates as primitive packed longs when the
	 *         {@link LightChunkGetter} implements {@link FastLightUpdateTarget}, eliminating
	 *         per-section {@link SectionPos} allocations (~5.3 MB/6 s across GUI/chunk bursts).
	 */
	@Overwrite
	protected void swapSectionMap() {
		if (!this.changedSections.isEmpty()) {
			M copy = this.updatingSectionData.copy();
			copy.disableCache();
			this.visibleSectionData = copy;
			this.changedSections.clear();
		}
		if (this.ephemera$setUp.isEmpty() && this.sectionsAffectedByLightUpdates.isEmpty()) return;
		if (this.chunkSource instanceof LightNotifications.Target server) {
			if (!this.sectionsAffectedByLightUpdates.isEmpty()) this.ephemera$setUp.removeAll(this.sectionsAffectedByLightUpdates);
			server.ephemera$onLightUpdates(this.layer, this.sectionsAffectedByLightUpdates.toLongArray(),
				this.ephemera$setUp.toLongArray());
		} else {
			this.sectionsAffectedByLightUpdates.addAll(this.ephemera$setUp);
			LongIterator it = this.sectionsAffectedByLightUpdates.iterator();
			if (this.chunkSource instanceof FastLightUpdateTarget fast) {
				while (it.hasNext()) {
					fast.ephemera$onLightUpdate(this.layer, it.nextLong());
				}
			} else {
				while (it.hasNext()) {
					this.chunkSource.onLightUpdate(this.layer, SectionPos.of(it.nextLong()));
				}
			}
		}
		this.ephemera$setUp.clear();
		this.ephemera$setUp.trim(512);
		this.sectionsAffectedByLightUpdates.clear();
	}

	/**
	 * Collects them apart from sections whose light changed, see {@link LightNotifications}. A section
	 * set up in a lit column without light that was read for it is derived from the sections above.
	 * It exists nowhere on disk, and the next load could not always derive it again, so it counts as
	 * a change.
	 */
	@Inject(method = "markSectionAndNeighborsAsAffected", at = @At("HEAD"), cancellable = true)
	private void ephemera$markSetUp(long section, CallbackInfo ci) {
		if (!(this.chunkSource instanceof LightNotifications.Target)) return;
		if (this.lightOnInSection(section) && !this.queuedSections.containsKey(section)) {
			this.sectionsAffectedByLightUpdates.add(section);
		}
		int x = SectionPos.x(section), y = SectionPos.y(section), z = SectionPos.z(section);
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dy = -1; dy <= 1; dy++) this.ephemera$setUp.add(SectionPos.asLong(x + dx, y + dy, z + dz));
			}
		}
		ci.cancel();
	}
}
