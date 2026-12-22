package com.ephemera.render.backend;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL44C.*;

final class GlCoherentWritesTest {
	@Test
	void storageAndMappingAgreeOnlyForPersistentWriteOnlyBuffers() {
		int storage = GL_DYNAMIC_STORAGE_BIT | GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT;
		int mapping = GL_MAP_UNSYNCHRONIZED_BIT | GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT;
		assertEquals(storage | GL_MAP_COHERENT_BIT, GlCoherentWrites.flags(storage, true));
		assertEquals(mapping | GL_MAP_COHERENT_BIT, GlCoherentWrites.flags(mapping | GL_MAP_FLUSH_EXPLICIT_BIT, true));
		for (int flags : new int[] {0, GL_MAP_WRITE_BIT | GL_MAP_FLUSH_EXPLICIT_BIT, GL_MAP_PERSISTENT_BIT,
				storage | GL_MAP_READ_BIT, mapping | GL_MAP_READ_BIT | GL_MAP_FLUSH_EXPLICIT_BIT}) {
			assertEquals(flags, GlCoherentWrites.flags(flags, true));
		}
		assertEquals(storage, GlCoherentWrites.flags(storage, false));
		assertEquals(mapping | GL_MAP_FLUSH_EXPLICIT_BIT, GlCoherentWrites.flags(mapping | GL_MAP_FLUSH_EXPLICIT_BIT, false));
	}
}
