package com.ephemera.render.backend;

import com.ephemera.core.render.SmallNameSet;
import com.mojang.blaze3d.opengl.GlConst;
import com.mojang.blaze3d.opengl.Uniform;
import com.mojang.blaze3d.platform.*;
import java.util.Arrays;
import java.util.Map;
import java.util.function.ToIntFunction;

/** Binding order is fixed by the linked program. Values still come from the current pass. */
public final class GlProgramBindings {
	public interface Owner {
		GlProgramBindings ephemera$bindings(Map<String, Uniform> uniforms);
	}

	public static final int[] COMPARE = constants(CompareOp.values(), GlConst::toGl);
	public static final int[] POLYGON = constants(PolygonMode.values(), GlConst::toGl);
	public static final int[] FACTOR = constants(BlendFactor.values(), GlConst::toGl);
	public static final int[] BLEND = constants(BlendOp.values(), GlConst::toGl);

	private static <T> int[] constants(T[] values, ToIntFunction<T> convert) {
		int[] ids = new int[values.length];
		for (int i = 0; i < ids.length; i++) ids[i] = convert.applyAsInt(values[i]);
		return ids;
	}

	public final long uniformBufferMask;
	public final Map<String, Uniform> uniforms;
	public final GlUniformEntrySet<Map.Entry<String, Uniform>> all, textures;
	private final int[] locations = new int[32], generations = new int[32];

	@SuppressWarnings("unchecked")
	public GlProgramBindings(Map<String, Uniform> uniforms) {
		this.uniforms = uniforms;
		Map.Entry<String, Uniform>[] entries = uniforms.entrySet().toArray(new Map.Entry[0]);
		this.all = new GlUniformEntrySet<>(entries);
		Map.Entry<String, Uniform>[] filtered = new Map.Entry[entries.length];
		int count = 0;
		long buffers = 0;
		for (var entry : entries) {
			if (entry.getValue() instanceof Uniform.Ubo) buffers |= SmallNameSet.bit(entry.getKey());
			else filtered[count++] = entry;
		}
		this.uniformBufferMask = buffers;
		this.textures = new GlUniformEntrySet<>(Arrays.copyOf(filtered, count));
		Arrays.fill(locations, -1);
	}

	public boolean assigned(int location, int unit, int generation) {
		return unit >= 0 && unit < locations.length && location >= 0
			&& locations[unit] == location && generations[unit] == generation;
	}

	public void assign(int location, int unit, int generation) {
		if (unit < 0 || unit >= locations.length || location < 0) return;
		locations[unit] = location;
		generations[unit] = generation;
	}
}
