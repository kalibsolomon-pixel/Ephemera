package com.ephemera.render.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SectionBuildOrderTest {
	@Test
	void lateLayerCannotReplaceNewerGeometryOrEmptySection() {
		long pendingCutout = SectionBuildOrder.issue();
		long solid = SectionBuildOrder.issue();
		long empty = SectionBuildOrder.issue();
		// A pending task must not starve a completed build while edits keep arriving.
		assertFalse(SectionBuildOrder.stale(0, solid));
		assertTrue(SectionBuildOrder.stale(solid, pendingCutout));
		assertFalse(SectionBuildOrder.stale(solid, empty));
		assertTrue(SectionBuildOrder.stale(empty, solid));
		assertTrue(SectionBuildOrder.stale(empty, pendingCutout));
	}

	@Test
	void recyclingASectionRejectsAllOldBuildsEvenIfNoneHadFinished() {
		long preReset = SectionBuildOrder.issue();
		long reset = SectionBuildOrder.resetThrough();
		assertTrue(SectionBuildOrder.stale(reset, preReset));
		assertFalse(SectionBuildOrder.stale(reset, SectionBuildOrder.issue()));
		assertFalse(SectionBuildOrder.stale(reset, 0), "allow untagged external meshes and reset sentinels");
	}
}
