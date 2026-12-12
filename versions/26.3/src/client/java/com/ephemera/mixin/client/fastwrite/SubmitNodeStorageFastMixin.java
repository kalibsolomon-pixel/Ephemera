package com.ephemera.mixin.client.fastwrite;

import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.phase.TranslucentFeatureRenderPhase;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Eliminates the per-call capturing lambda allocation in MC 26.3's {@link SubmitNodeStorage#order(int)}
 * ({@code submitsPerOrder.computeIfAbsent(order, i -> new SubmitNodeCollection(this.useImprovedTransparency, this.seeThrough))},
 * measured at 30.6 MB / 6s in {@code dense_world_crowd}) by probing {@code get(order)} first and
 * constructing directly on miss.
 */
@Mixin(SubmitNodeStorage.class)
abstract class SubmitNodeStorageFastMixin {
	@Shadow @Final private Int2ObjectAVLTreeMap<SubmitNodeCollection> submitsPerOrder;
	@Shadow @Final private TranslucentFeatureRenderPhase seeThrough;
	@Shadow @Final private boolean useImprovedTransparency;

	/**
	 * @author Ephemera
	 * @reason Replaces {@code computeIfAbsent} with a zero-allocation {@code get}-then-{@code put}
	 *         lookup, eliminating capturing lambda allocations on every entity/model/shadow/item submit.
	 */
	@Overwrite
	public SubmitNodeCollection order(int order) {
		SubmitNodeCollection existing = this.submitsPerOrder.get(order);
		if (existing != null) {
			return existing;
		}
		SubmitNodeCollection created = new SubmitNodeCollection(this.useImprovedTransparency, this.seeThrough);
		this.submitsPerOrder.put(order, created);
		return created;
	}
}
