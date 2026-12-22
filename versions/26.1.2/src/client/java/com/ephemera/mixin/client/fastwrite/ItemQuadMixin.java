package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.ItemQuad;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BakedQuad.class)
abstract class ItemQuadMixin implements ItemQuad {
	@Unique private float[] ephemera$corners;

	@Override
	public float[] ephemera$corners() {
		float[] corners = this.ephemera$corners;
		if (corners == null) {
			BakedQuad quad = (BakedQuad) (Object) this;
			corners = new float[20];
			for (int i = 0, at = 0; i < 4; i++) {
				Vector3fc position = quad.position(i);
				long uv = quad.packedUV(i);
				corners[at++] = position.x();
				corners[at++] = position.y();
				corners[at++] = position.z();
				corners[at++] = UVPair.unpackU(uv);
				corners[at++] = UVPair.unpackV(uv);
			}
			this.ephemera$corners = corners;
		}
		return corners;
	}

	@Override
	public Direction ephemera$direction() {
		return ((BakedQuad) (Object) this).direction();
	}

	@Override
	public int ephemera$tint() {
		return ((BakedQuad) (Object) this).materialInfo().tintIndex();
	}

	@Override
	public int ephemera$light(int light) {
		return LightCoordsUtil.lightCoordsWithEmission(light, ((BakedQuad) (Object) this).materialInfo().lightEmission());
	}
}
