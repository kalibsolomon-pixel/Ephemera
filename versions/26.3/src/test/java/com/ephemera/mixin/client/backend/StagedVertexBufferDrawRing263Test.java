package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.StagedDrawExecuteInfoCache;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class StagedVertexBufferDrawRing263Test {
	@Test
	void fourSlotRingMatchesNullCustomIndexBufferAndTopology() {
		StagedDrawExecuteInfoCache cache = new StagedVertexBufferDrawMixin() {};
		// On MC 26.3, customIndexBuffer is null for standard sequential-index quad draws.
		// Calling info.indexBuffer() would invoke RenderSystem.getSequentialBuffer(); the ring must
		// match the stored customIndexBuffer reference directly instead.
		var quads = new StagedVertexBuffer.ExecuteInfo(null, null, IndexType.SHORT, 0, 0, 24, PrimitiveTopology.QUADS);
		var tris = new StagedVertexBuffer.ExecuteInfo(null, null, IndexType.SHORT, 0, 0, 24, PrimitiveTopology.TRIANGLES);
		cache.ephemera$storeExecuteInfo(quads, null, PrimitiveTopology.QUADS);
		cache.ephemera$storeExecuteInfo(tris, null, PrimitiveTopology.TRIANGLES);

		assertSame(quads, cache.ephemera$findExecuteInfo(null, null, IndexType.SHORT, 0, 0, 24, PrimitiveTopology.QUADS));
		assertSame(tris, cache.ephemera$findExecuteInfo(null, null, IndexType.SHORT, 0, 0, 24, PrimitiveTopology.TRIANGLES));
		assertNull(cache.ephemera$findExecuteInfo(null, null, IndexType.SHORT, 0, 0, 24, PrimitiveTopology.LINES));

		cache.ephemera$clearExecuteInfoCache();
		assertNull(cache.ephemera$findExecuteInfo(null, null, IndexType.SHORT, 0, 0, 24, PrimitiveTopology.QUADS));
	}
}
