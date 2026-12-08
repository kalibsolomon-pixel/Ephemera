package com.ephemera.render.backend;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class PersistentUnmapTest {
	@Test
	void closingAnOldViewAgainLeavesTheLiveMappingAlone() {
		AtomicInteger references = new AtomicInteger(1);
		PersistentUnmap.Owner owner = references::decrementAndGet;
		PersistentUnmap first = new PersistentUnmap(owner);
		first.run();
		assertEquals(0, references.get());

		references.incrementAndGet();
		PersistentUnmap second = new PersistentUnmap(owner);
		first.run();
		assertEquals(1, references.get());
		second.run();
		second.run();
		assertEquals(0, references.get());
	}
}
