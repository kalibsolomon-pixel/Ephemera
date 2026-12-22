package com.ephemera.mixin.client.terrain;

import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.joml.FrustumIntersection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(Frustum.class)
abstract class FrustumFastMixin {
	@Shadow @Final private FrustumIntersection intersection;
	@Shadow private double camX;
	@Shadow private double camY;
	@Shadow private double camZ;

	/**
	 * @author Ephemera
	 * @reason A visibility query needs only the positive vertex test for each plane.
	 */
	@Overwrite
	public boolean isVisible(AABB box) {
		return intersection.testAab(
			(float) (box.minX - camX), (float) (box.minY - camY), (float) (box.minZ - camZ),
			(float) (box.maxX - camX), (float) (box.maxY - camY), (float) (box.maxZ - camZ));
	}
}
