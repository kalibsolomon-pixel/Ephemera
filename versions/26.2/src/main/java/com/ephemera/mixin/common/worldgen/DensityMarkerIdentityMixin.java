package com.ephemera.mixin.common.worldgen;

import com.ephemera.EphemeraCommon;
import com.ephemera.engine.worldgen.DensityGraphReconstruction;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Single-visit identity override of {@link DensityFunctions.MarkerOrMarked#mapChildren} on the
 * concrete {@code DensityFunctions$Marker} record. Targets only {@code DensityFunctions$Marker}
 * (never the {@code MarkerOrMarked} interface) so {@code NoiseChunk}'s stateful cache wrappers are
 * completely untouched, while eliminating ~35 MB / 6s of identical {@code Marker} wrapper rebuilds
 * during per-chunk noise-router walks on MC 26.2.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Marker")
public abstract class DensityMarkerIdentityMixin implements DensityFunctions.MarkerOrMarked {
	@Shadow @Final private DensityFunction wrapped;

	@Override
	public DensityFunction mapChildren(DensityFunction.Visitor visitor) {
		if (!EphemeraCommon.config().engineFastWorldgenNoise || !DensityGraphReconstruction.markerReady()) {
			return DensityFunctions.MarkerOrMarked.super.mapChildren(visitor);
		}
		DensityFunction mapped = visitor.apply(this.wrapped);
		if (mapped == this.wrapped) {
			return this;
		}
		DensityFunction rebuilt = DensityGraphReconstruction.marker(this, mapped);
		if (rebuilt != null) {
			return rebuilt;
		}
		return DensityFunctions.MarkerOrMarked.super.mapChildren(DensityGraphReconstruction.constantVisitor(mapped));
	}
}
