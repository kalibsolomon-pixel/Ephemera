package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRun;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BufferBuilder.class)
abstract class VertexRunBufferMixin implements VertexRun {
	@Unique private static final int EPHEMERA$MAX_VERTICES = 16777215;

	@Shadow @Final private ByteBufferBuilder buffer;
	@Shadow @Final private VertexFormat.Mode mode;
	@Shadow @Final private int vertexSize;
	@Shadow @Final private int initialElementsToFill;
	@Shadow @Final private int[] offsetsByElement;
	@Shadow private long vertexPointer;
	@Shadow private int vertices;
	@Shadow private int elementsToFill;
	@Shadow private boolean building;

	@Unique private @Nullable Layout ephemera$layout;
	@Unique private boolean ephemera$layoutKnown;

	@Override
	public @Nullable Layout ephemera$layout(int count) {
		if (!this.building || this.elementsToFill != 0 || this.vertices > EPHEMERA$MAX_VERTICES - count) return null;
		if (!this.ephemera$layoutKnown) {
			this.ephemera$layoutKnown = true;
			this.ephemera$layout = this.ephemera$findLayout();
		}
		return this.ephemera$layout;
	}

	@Unique
	private @Nullable Layout ephemera$findLayout() {
		int known = VertexFormatElement.COLOR.mask() | VertexFormatElement.UV0.mask() | VertexFormatElement.UV1.mask()
			| VertexFormatElement.UV2.mask() | VertexFormatElement.NORMAL.mask();
		// Lines get every vertex twice, which only the game's own method does.
		if (this.mode != VertexFormat.Mode.QUADS || (this.initialElementsToFill & ~known) != 0
				|| this.offsetsByElement[VertexFormatElement.POSITION.id()] != 0) {
			return null;
		}
		return new Layout(this.vertexSize, this.ephemera$offset(VertexFormatElement.COLOR), this.ephemera$offset(VertexFormatElement.UV0),
			this.ephemera$offset(VertexFormatElement.UV1), this.ephemera$offset(VertexFormatElement.UV2),
			this.ephemera$offset(VertexFormatElement.NORMAL));
	}

	@Unique
	private int ephemera$offset(VertexFormatElement element) {
		return (this.initialElementsToFill & element.mask()) == 0 ? -1 : this.offsetsByElement[element.id()];
	}

	@Override
	public long ephemera$reserveVertices(int count) {
		long first = this.buffer.reserve(count * this.vertexSize);
		this.vertices += count;
		this.vertexPointer = first + (long) (count - 1) * this.vertexSize;
		return first;
	}
}
