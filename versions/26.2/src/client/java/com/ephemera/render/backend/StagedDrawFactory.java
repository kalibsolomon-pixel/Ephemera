package com.ephemera.render.backend;

import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.client.renderer.StagedVertexBuffer;

/** Creates {@link StagedVertexBuffer.Draw} instances on pool miss (warmup / overflow only). */
public final class StagedDrawFactory {
	private static final MethodHandle CTOR = resolveCtor();

	private StagedDrawFactory() {}

	private static MethodHandle resolveCtor() {
		try {
			MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(
				StagedVertexBuffer.Draw.class, MethodHandles.lookup());
			return lookup.findConstructor(
				StagedVertexBuffer.Draw.class,
				MethodType.methodType(void.class, VertexFormat.class, PrimitiveTopology.class, VertexSorting.class)
			);
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	public static StagedVertexBuffer.Draw create(
		VertexFormat format,
		PrimitiveTopology topology,
		VertexSorting quadSorting
	) {
		try {
			return (StagedVertexBuffer.Draw) CTOR.invokeExact(format, topology, quadSorting);
		} catch (Throwable t) {
			if (t instanceof RuntimeException re) throw re;
			if (t instanceof Error err) throw err;
			throw new RuntimeException(t);
		}
	}
}
