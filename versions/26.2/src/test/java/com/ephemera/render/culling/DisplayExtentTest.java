package com.ephemera.render.culling;

import com.mojang.math.Transformation;
import net.minecraft.world.entity.Display;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DisplayExtentTest {
	@Test void slotCollisionsAndChangingEndpointsCannotHideALargerDisplay() {
		var small = Display.GenericInterpolator.constant(Transformation.IDENTITY);
		var large = new Transformation(new Vector3f(3, 4, 0), null, new Vector3f(-7, 1, 2), null);
		var fixed = Display.GenericInterpolator.constant(large);
		assertEquals(1f, DrawDistanceLimits.extent(10, small).scale);
		assertEquals(7f, DrawDistanceLimits.extent(266, fixed).scale);
		assertEquals(0f, DrawDistanceLimits.extent(10, small).reach);
		var end = new Transformation[] { Transformation.IDENTITY };
		Display.GenericInterpolator<Transformation> moving = t -> t == 0f ? Transformation.IDENTITY : end[0];
		assertEquals(1f, DrawDistanceLimits.extent(10, moving).scale);
		end[0] = large;
		assertEquals(5f, DrawDistanceLimits.extent(10, moving).reach);
		assertEquals(7f, DrawDistanceLimits.extent(10, moving).scale);
	}
}
