package com.ephemera.mixin.client.culling;

import java.util.List;
import java.util.RandomAccess;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Eliminates the per-call {@code ImmutableCollections$ListItr} allocation in
 * {@link Model#resetPose()}, which runs on every rendered entity/armor model each frame.
 */
@Mixin(Model.class)
abstract class ModelResetPoseFastMixin {
	@Shadow @Final private List<ModelPart> allParts;

	/**
	 * @author Ephemera
	 * @reason Indexed loop avoids per-call List.iterator() allocation over Model.allParts.
	 */
	@Overwrite
	public final void resetPose() {
		List<ModelPart> parts = this.allParts;
		if (parts instanceof RandomAccess) {
			for (int i = 0, n = parts.size(); i < n; i++) {
				parts.get(i).resetPose();
			}
		} else {
			for (ModelPart part : parts) {
				part.resetPose();
			}
		}
	}
}
