package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.CompactNonNullIterable;
import com.ephemera.render.backend.FeatureRendererMapFastAccess;
import java.lang.reflect.Method;
import java.util.Collections;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.FeatureRendererMap;
import net.minecraft.client.renderer.feature.FeatureRendererType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces {@link FeatureRendererMap#values()}'s per-call Guava {@code Iterables.filter} +
 * {@code Arrays.asList} + {@code Iterators$5} wrapper chain (invoked twice per
 * {@code FeatureRenderDispatcher.prepareFrameWithContext}) with compact non-null snapshots rebuilt
 * only when {@link FeatureRendererMap#put} mutates the table, plus filtered views containing only
 * renderers that actually override {@code beginPrepare} or {@code finishPrepare}.
 */
@Mixin(FeatureRendererMap.class)
abstract class FeatureRendererMapFastMixin implements FeatureRendererMapFastAccess {
	@Shadow private FeatureRenderer<?>[] renderers;

	@Unique private final CompactNonNullIterable<FeatureRenderer<?>> ephemera$values = new CompactNonNullIterable<>();
	@Unique private final CompactNonNullIterable<FeatureRenderer<?>> ephemera$beginValues = new CompactNonNullIterable<>();
	@Unique private final CompactNonNullIterable<FeatureRenderer<?>> ephemera$finishValues = new CompactNonNullIterable<>();
	@Unique private boolean ephemera$hasBeginPrepare;
	@Unique private boolean ephemera$hasFinishPrepare;
	@Unique private boolean ephemera$valuesDirty = true;

	@Inject(method = "put", at = @At("TAIL"))
	private void ephemera$markValuesDirty(FeatureRendererType<?> type, FeatureRenderer<?> renderer, CallbackInfo ci) {
		this.ephemera$valuesDirty = true;
	}

	@Unique
	private static boolean ephemera$overridesLifecycle(Class<?> cls, String name) {
		try {
			Method m = cls.getMethod(name, FeatureFrameContext.class);
			return m.getDeclaringClass() != FeatureRenderer.class;
		} catch (Throwable t) {
			return true; // Fail safe: invoke if reflection is unavailable.
		}
	}

	@Unique
	private void ephemera$ensureSnapshots() {
		if (!this.ephemera$valuesDirty) {
			return;
		}
		FeatureRenderer<?>[] all = this.renderers;
		this.ephemera$values.rebuild(all);
		int beginCount = 0;
		int finishCount = 0;
		FeatureRenderer<?>[] beginArr = new FeatureRenderer<?>[all.length];
		FeatureRenderer<?>[] finishArr = new FeatureRenderer<?>[all.length];
		for (FeatureRenderer<?> r : all) {
			if (r == null) {
				continue;
			}
			Class<?> cls = r.getClass();
			if (ephemera$overridesLifecycle(cls, "beginPrepare")) {
				beginArr[beginCount++] = r;
			}
			if (ephemera$overridesLifecycle(cls, "finishPrepare")) {
				finishArr[finishCount++] = r;
			}
		}
		this.ephemera$hasBeginPrepare = beginCount > 0;
		this.ephemera$hasFinishPrepare = finishCount > 0;
		this.ephemera$beginValues.rebuild(beginArr);
		this.ephemera$finishValues.rebuild(finishArr);
		this.ephemera$valuesDirty = false;
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-frame {@code Arrays$ArrayList}, {@code Iterables$4}, and Guava
	 *         {@code Iterators$5} allocations on every {@code FeatureRenderDispatcher} frame pass.
	 */
	@Overwrite
	public Iterable<FeatureRenderer<?>> values() {
		ephemera$ensureSnapshots();
		return this.ephemera$values;
	}

	@Override
	public Iterable<FeatureRenderer<?>> ephemera$beginPrepareValues() {
		ephemera$ensureSnapshots();
		return this.ephemera$hasBeginPrepare ? this.ephemera$beginValues : Collections.emptyList();
	}

	@Override
	public Iterable<FeatureRenderer<?>> ephemera$finishPrepareValues() {
		ephemera$ensureSnapshots();
		return this.ephemera$hasFinishPrepare ? this.ephemera$finishValues : Collections.emptyList();
	}
}
