package com.ephemera.mixin.client.backend;

import com.mojang.blaze3d.vertex.BufferBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The only {@link BufferBuilder} fields a build changes; every other field is fixed by the
 * constructor's (buffer, topology, format). Only primitives are exposed, so one shared accessor
 * serves MC 26.2 and 26.3 even though 26.3 moved {@code VertexFormat}/{@code PrimitiveTopology}.
 */
@Mixin(BufferBuilder.class)
public interface BufferBuilderResetAccess {
	@Accessor("building") void ephemera$resetBuilding(boolean building);
	@Accessor("vertexPointer") void ephemera$resetVertexPointer(long pointer);
	@Accessor("vertices") void ephemera$resetVertices(int vertices);
	@Accessor("elementsToFill") void ephemera$resetElementsToFill(int mask);
}
