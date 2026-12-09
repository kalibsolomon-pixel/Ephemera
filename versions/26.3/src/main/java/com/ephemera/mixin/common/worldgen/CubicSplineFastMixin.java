package com.ephemera.mixin.common.worldgen;

import net.minecraft.util.BoundedFloatFunction;
import net.minecraft.util.CubicSpline;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/**
 * Eliminates Java {@code Stream} / {@code ReferencePipeline} / {@code Spliterator} allocations
 * inside {@link CubicSpline.Multipoint#mapCoordinates} on MC 26.3+.
 */
@Mixin(CubicSpline.Multipoint.class)
abstract class CubicSplineFastMixin<I extends BoundedFloatFunction<?>> {
	@Shadow @Final private I coordinate;
	@Shadow @Final private float[] locations;
	@Shadow @Final private List<CubicSpline<I>> values;
	@Shadow @Final private float[] derivatives;

	/**
	 * @author Ephemera
	 * @reason Direct indexed loop avoids Stream pipeline + Spliterator + lambda allocations per spline node.
	 */
	@Overwrite
	@SuppressWarnings("unchecked")
	public <R extends BoundedFloatFunction<?>> CubicSpline<R> mapCoordinates(Function<I, R> visitor) {
		R mappedCoord = visitor.apply(this.coordinate);
		List<CubicSpline<I>> src = this.values;
		int n = src.size();
		ArrayList<CubicSpline<R>> mapped = null;
		for (int i = 0; i < n; i++) {
			CubicSpline<I> original = src.get(i);
			CubicSpline<R> child = original.mapCoordinates(visitor);
			if (mapped == null && child != original) {
				mapped = new ArrayList<>(n);
				for (int j = 0; j < i; j++) {
					mapped.add((CubicSpline<R>) src.get(j));
				}
			}
			if (mapped != null) {
				mapped.add(child);
			}
		}
		if (mappedCoord == this.coordinate && mapped == null) {
			return (CubicSpline<R>) (Object) this;
		}
		// Reusing a child is type-safe when mapping it produced the same instance.
		List<CubicSpline<R>> children = mapped != null
			? Collections.unmodifiableList(mapped)
			: (List<CubicSpline<R>>) (List<?>) List.copyOf(src);
		return new CubicSpline.Multipoint<>(mappedCoord, this.locations, children, this.derivatives);
	}
}
