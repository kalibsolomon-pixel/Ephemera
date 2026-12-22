package com.ephemera.render.instancing;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which model trees may be instanced, mutation detection, and the geometry cache's reload lifecycle. */
final class ModelInstancingEligibilityTest {
	private static ModelFeatureRenderer.Submit<Object> submit(ModelPart root, RenderType type, boolean decal) {
		var model = new Model<Object>(root, RenderTypes::entitySolid) {};
		var pose = new com.mojang.blaze3d.vertex.PoseStack().last();
		return new ModelFeatureRenderer.Submit<>(type, pose, model, null, 0, 0, -1, null, decal ? pose : null);
	}

	@Test
	void laterGlintExcludesOnlyItsOwnBaseUntilTheNextDispatch() throws ReflectiveOperationException {
		ModelPart shield = leaf(), mob = leaf();
		RenderType solid = RenderTypes.entitySolid(Identifier.withDefaultNamespace("test"));
		RenderType glint;
		try {
			glint = (RenderType) RenderTypes.class.getMethod("patternedShieldGlint").invoke(null);
		} catch (NoSuchMethodException olderVersion) {
			glint = (RenderType) RenderTypes.class.getMethod("entityGlint").invoke(null);
		}
		var body = submit(shield, solid, false);
		ModelInstancing.scanDispatch(List.of(body, submit(mob, solid, false), submit(shield, glint, false)), true);
		assertTrue(ModelInstancing.excludedByOverlay(shield));
		assertFalse(ModelInstancing.excludedByOverlay(mob));
		ModelInstancing.scanDispatch(List.of(body), true);
		assertFalse(ModelInstancing.excludedByOverlay(shield));
	}

	@Test
	void crumblingDecalExcludesItsBaseUntilReload() {
		ModelPart root = leaf();
		RenderType solid = RenderTypes.entitySolid(Identifier.withDefaultNamespace("test"));
		ModelInstancing.scanDispatch(List.of(submit(root, solid, false), submit(root, solid, true)), true);
		assertTrue(ModelInstancing.excludedByOverlay(root));
		InstancedGpu.onResourceReload();
		assertFalse(ModelInstancing.excludedByOverlay(root));
	}

	@Test
	void disabledScanDropsExclusionsWithoutReadingSubmits() {
		ModelPart root = leaf();
		RenderType solid = RenderTypes.entitySolid(Identifier.withDefaultNamespace("test"));
		ModelInstancing.scanDispatch(List.of(submit(root, solid, true)), true);
		assertTrue(ModelInstancing.excludedByOverlay(root));
		ModelInstancing.scanDispatch(new java.util.AbstractList<>() {
			@Override public net.minecraft.client.renderer.feature.submit.SubmitNode get(int index) {
				throw new AssertionError("disabled scan visited a submit");
			}
			@Override public int size() { return 1; }
		}, false);
		assertFalse(ModelInstancing.excludedByOverlay(root));
	}

	@Test
	void repeatedOrdinaryLayersDoNotDerivePipelinesDuringPreflight() throws Exception {
		InstancedGpu.onResourceReload();
		var field = InstancedGpu.class.getDeclaredField("MODEL_PIPELINES");
		field.setAccessible(true);
		ModelPart root = leaf();
		var body = submit(root, RenderTypes.entitySolid(Identifier.withDefaultNamespace("test")), false);
		ModelInstancing.scanDispatch(List.of(body, body), true);
		assertFalse(ModelInstancing.excludedByOverlay(root));
		assertTrue(((Map<?, ?>) field.get(null)).isEmpty());
	}

	@Test
	void worldUnloadDropsOverlayRootsEvenWithTheFullSweepDisabled() throws Exception {
		var config = com.ephemera.EphemeraCommon.class.getDeclaredField("config");
		config.setAccessible(true);
		Object original = config.get(null);
		try {
			var cfg = new com.ephemera.core.config.EphemeraConfig();
			cfg.memoryLeakGuard = false;
			config.set(null, cfg);
			ModelPart root = leaf();
			var solid = RenderTypes.entitySolid(Identifier.withDefaultNamespace("test"));
			ModelInstancing.scanDispatch(List.of(submit(root, solid, true)), true);
			assertTrue(ModelInstancing.excludedByOverlay(root));
			com.ephemera.engine.client.MemoryLeakGuard.onWorldUnload();
			assertFalse(ModelInstancing.excludedByOverlay(root));
		} finally {
			config.set(null, original);
		}
	}

	private static ModelPart.Cube cube() {
		return new ModelPart.Cube(0, 0, -2f, -2f, -2f, 4f, 4f, 4f, 0f, 0f, 0f, false, 64f, 64f, EnumSet.allOf(Direction.class));
	}

	private static ModelPart leaf() {
		return new ModelPart(List.of(cube()), new HashMap<>());
	}

	@Test
	void cubeSubclassesAndEmptyTreesStayOnTheCpuPath() {
		ModelPart.Cube custom = new ModelPart.Cube(0, 0, 0f, 0f, 0f, 1f, 1f, 1f, 0f, 0f, 0f, false, 16f, 16f,
			EnumSet.allOf(Direction.class)) {};
		assertNull(ModelGeometry.bake(new ModelPart(List.of(custom), new HashMap<>())), "a Cube subclass may draw differently");
		assertNull(ModelGeometry.bake(new ModelPart(List.of(), new HashMap<>())), "nothing to draw");
		assertNotNull(ModelGeometry.bake(leaf()));
	}

	@Test
	void faceSubsetsBakeOnlyTheirPolygons() {
		ModelPart.Cube twoFaces = new ModelPart.Cube(0, 0, 0f, 0f, 0f, 2f, 2f, 2f, 0f, 0f, 0f, false, 16f, 16f,
			EnumSet.of(Direction.UP, Direction.NORTH));
		ModelGeometry geometry = ModelGeometry.bake(new ModelPart(List.of(twoFaces), new HashMap<>()));
		assertNotNull(geometry);
		assertEquals(2, geometry.quadCount());
		assertEquals(8, geometry.vertexCount());
	}

	@Test
	void validationCatchesReplacedPolygonsAndAddedChildren() {
		Map<String, ModelPart> children = new LinkedHashMap<>();
		children.put("a", leaf());
		ModelPart root = new ModelPart(List.of(cube()), children);
		ModelGeometry geometry = ModelGeometry.bake(root);
		assertNotNull(geometry);
		assertTrue(geometry.validate(1L));
		assertTrue(geometry.validate(1L), "cached for the stamp");

		ModelPart.Cube first = root.getChild("a").getRandomCube(net.minecraft.util.RandomSource.create(1L));
		ModelPart.Polygon old = first.polygons[0];
		first.polygons[0] = new ModelPart.Polygon(old.vertices(), old.normal());
		assertFalse(geometry.validate(2L), "a replaced polygon must re-bake");
		first.polygons[0] = old;
		assertTrue(geometry.validate(3L));

		children.put("b", leaf());
		assertFalse(geometry.validate(4L), "an added child must re-bake");
	}

	@Test
	void cacheReusesGeometryAndClearsOnlyBetweenCycles() {
		ModelGeometryCache.requestClear();
		ModelGeometryCache.applyPendingClear();
		long epoch = ModelGeometryCache.epoch();
		ModelPart first = leaf();
		ModelPart second = leaf();
		ModelGeometry a = ModelGeometryCache.geometry(first);
		ModelGeometry b = ModelGeometryCache.geometry(second);
		assertNotNull(a);
		assertNotNull(b);
		assertSame(a, ModelGeometryCache.geometry(first));
		assertEquals(0, a.baseVertex());
		assertEquals(a.vertexCount(), b.baseVertex(), "the arena packs models back to back");
		assertEquals((a.vertexCount() + b.vertexCount()) * ModelGeometry.VERTEX_BYTES, ModelGeometryCache.arenaBytes());

		// A mutated tree re-bakes under its key, but earlier arena ranges stay put for this frame.
		ModelGeometryCache.invalidate(first);
		ModelGeometry rebaked = ModelGeometryCache.geometry(first);
		assertNotSame(a, rebaked);
		assertEquals(a.vertexCount() + b.vertexCount(), rebaked.baseVertex());
		assertEquals(b.vertexCount(), b.baseVertex());

		// A reload request waits for the next cycle boundary.
		ModelGeometryCache.requestClear();
		assertSame(b, ModelGeometryCache.geometry(second));
		ModelGeometryCache.applyPendingClear();
		assertEquals(epoch + 1, ModelGeometryCache.epoch());
		assertEquals(0, ModelGeometryCache.arenaBytes());
		ModelGeometry fresh = ModelGeometryCache.geometry(second);
		assertNotSame(b, fresh);
		assertEquals(0, fresh.baseVertex());
	}

	@Test
	void unbakeableRootsAreRememberedAndNotRetried() {
		ModelGeometryCache.requestClear();
		ModelGeometryCache.applyPendingClear();
		ModelPart empty = new ModelPart(List.of(), new HashMap<>());
		assertNull(ModelGeometryCache.geometry(empty));
		assertNull(ModelGeometryCache.geometry(empty));
		assertEquals(1, ModelGeometryCache.size());
	}
}
