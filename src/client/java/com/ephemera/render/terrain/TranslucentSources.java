package com.ephemera.render.terrain;

import java.util.Arrays;

/** Draw order and instance addressing are fixed until visibility, vertex layout or layer membership changes. */
final class TranslucentSources {
	SectionDrawState[] states = new SectionDrawState[128];
	int[] uniforms = new int[128], bases = new int[128], instances = new int[128];
	int count;

	void add(SectionDrawState state, int uniform, int base, int instance) {
		if (count == states.length) {
			int capacity = count << 1;
			states = Arrays.copyOf(states, capacity);
			uniforms = Arrays.copyOf(uniforms, capacity);
			bases = Arrays.copyOf(bases, capacity);
			instances = Arrays.copyOf(instances, capacity);
		}
		states[count] = state;
		uniforms[count] = uniform;
		bases[count] = base;
		instances[count++] = instance;
	}

	void clear() {
		Arrays.fill(states, 0, count, null);
		count = 0;
	}
}
