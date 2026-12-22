package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexSorting;

/** Implemented by {@code MeshData}. */
public interface MeshSortAccess {
	/** Sorts without keeping the sort state. Returns false, with nothing changed, when the game must sort. */
	boolean ephemera$sortOnce(ByteBufferBuilder target, VertexSorting sorting);
}
