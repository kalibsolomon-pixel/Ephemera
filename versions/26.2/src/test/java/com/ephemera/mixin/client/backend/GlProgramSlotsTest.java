package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.SmallNameSet;
import com.ephemera.render.backend.GlProgramBindings;
import com.mojang.blaze3d.opengl.Uniform;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GlProgramSlotsTest {
	@Test
	void onlyDirtyProgramBuffersOrOverflowRequireTheFullWalk() {
		var uniforms = new HashMap<String, Uniform>();
		uniforms.put(new String("Projection"), new Uniform.Ubo(0));
		uniforms.put("CustomBlock", new Uniform.Ubo(1));
		var plan = new GlProgramBindings(uniforms);
		var dirty = new SmallNameSet(8);
		dirty.add("Sampler0");
		dirty.add("Fog");
		assertFalse(dirty.mayIntersect(plan.uniformBufferMask));
		dirty.add("Projection");
		assertTrue(dirty.mayIntersect(plan.uniformBufferMask));
		dirty.clear();
		dirty.add("CustomBlock");
		assertTrue(dirty.mayIntersect(plan.uniformBufferMask));
	}

	@Test
	void alternatingProgramsRetainIndependentAssignmentsBeyondTheOldTableSize() {
		var owners = new GlProgramSlotsMixin[129];
		var plans = new GlProgramBindings[owners.length];
		for (int i = 0; i < owners.length; i++) {
			owners[i] = new GlProgramSlotsMixin() {};
			plans[i] = owners[i].ephemera$bindings(new HashMap<String, Uniform>());
			plans[i].assign(i, 0, 7);
		}
		for (int i = 0; i < owners.length; i++) {
			var plan = owners[i].ephemera$bindings(plans[i].uniforms);
			assertSame(plans[i], plan);
			assertTrue(plan.assigned(i, 0, 7));
			assertFalse(plan.assigned(i, 0, 8));
			assertNotSame(plan, owners[i].ephemera$bindings(new HashMap<>()));
		}
	}
}
