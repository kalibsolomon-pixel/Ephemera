package com.ephemera.render.instancing;

import com.ephemera.core.render.InstanceRecordLayout;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.object.chest.ChestModel;
import net.minecraft.core.Direction;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Instanced geometry and instance records against vanilla {@code ModelPart.render}: every vertex
 * the shader would emit, decoded on the CPU, must match vanilla's position, UV and quantized
 * normal, in vanilla's order, for mirrored, inflated, negative-scale, hidden, {@code skipDraw} and
 * chest-lid poses.
 */
final class InstanceRecordLayoutTest {
	private static final int LIGHT = 0x00F000A0;
	private static final int OVERLAY = 0x000A0003;
	private static final int COLOR = 0xFF80C0FF;

	/** One emitted vertex: position, UV and the normal bytes vanilla would store. */
	private record Vertex(float x, float y, float z, float u, float v, int normal) {}

	private static final class Recorder implements VertexConsumer {
		final List<Vertex> vertices = new ArrayList<>();
		private float x, y, z, u, v;
		private boolean pending;

		private void flush() {
			if (pending) {
				vertices.add(new Vertex(x, y, z, u, v, 0));
				pending = false;
			}
		}

		@Override
		public VertexConsumer addVertex(float x, float y, float z) {
			flush();
			this.x = x;
			this.y = y;
			this.z = z;
			pending = true;
			return this;
		}

		@Override
		public VertexConsumer setColor(int r, int g, int b, int a) {
			return this;
		}

		@Override
		public VertexConsumer setColor(int color) {
			return this;
		}

		@Override
		public VertexConsumer setUv(float u, float v) {
			this.u = u;
			this.v = v;
			return this;
		}

		@Override
		public VertexConsumer setUv1(int u, int v) {
			return this;
		}

		@Override
		public VertexConsumer setUv2(int u, int v) {
			return this;
		}

		// No @Override: abstract from 26.3 on, absent in 26.2.
		public VertexConsumer setUv3(float u, float v) {
			return this;
		}

		@Override
		public VertexConsumer setNormal(float nx, float ny, float nz) {
			vertices.add(new Vertex(x, y, z, u, v, InstanceRecordLayout.packNormal(nx, ny, nz)));
			pending = false;
			return this;
		}

		@Override
		public VertexConsumer setLineWidth(float width) {
			return this;
		}
	}

	private static ModelPart.Cube cube(float x, float y, float z, float w, float h, float d, float grow, boolean mirror) {
		return new ModelPart.Cube(4, 8, x, y, z, w, h, d, grow, grow, grow, mirror, 64f, 64f, EnumSet.allOf(Direction.class));
	}

	private static ModelPart part(List<ModelPart.Cube> cubes, Map<String, ModelPart> children) {
		return new ModelPart(cubes, children);
	}

	/** root -> {body -> {head (mirrored), leg (negative + non-uniform scale), lid (skipDraw) -> knob, marker}, ghost (hidden) -> tail}. */
	private static ModelPart testTree(Map<String, ModelPart> named) {
		ModelPart head = part(List.of(cube(-2, -4, -2, 4, 4, 4, 0f, true)), new LinkedHashMap<>());
		head.setPos(0f, -3f, -4f);
		head.setRotation(0.5f, 0.25f, 0f);
		ModelPart leg = part(List.of(cube(-1, 0, -1, 2, 6, 2, 0f, false)), new LinkedHashMap<>());
		leg.setPos(3f, 6f, 1f);
		leg.xScale = -1f;
		leg.yScale = 1.5f;
		leg.xRot = -0.4f;
		ModelPart knob = part(List.of(cube(-1, -1, -1, 2, 2, 1, 0f, false)), new LinkedHashMap<>());
		knob.setPos(0f, 1f, 8f);
		Map<String, ModelPart> lidChildren = new LinkedHashMap<>();
		lidChildren.put("knob", knob);
		ModelPart lid = part(List.of(cube(-3, -1, -3, 6, 1, 6, 0f, false)), lidChildren);
		lid.skipDraw = true;
		lid.xRot = -0.7f;
		ModelPart marker = part(List.of(), new LinkedHashMap<>());
		Map<String, ModelPart> bodyChildren = new LinkedHashMap<>();
		bodyChildren.put("head", head);
		bodyChildren.put("leg", leg);
		bodyChildren.put("lid", lid);
		bodyChildren.put("marker", marker);
		ModelPart body = part(List.of(cube(-4, -2, -3, 8, 6, 6, 0.25f, false), cube(-1, 4, -1, 2, 2, 2, 0.5f, true)), bodyChildren);
		body.setPos(0f, 4f, 2f);
		body.setRotation(0.3f, -0.2f, 0.1f);
		ModelPart tail = part(List.of(cube(0, 0, 0, 1, 1, 4, 0f, false)), new LinkedHashMap<>());
		Map<String, ModelPart> ghostChildren = new LinkedHashMap<>();
		ghostChildren.put("tail", tail);
		ModelPart ghost = part(List.of(cube(0, 0, 0, 2, 2, 2, 0f, false)), ghostChildren);
		ghost.visible = false;
		Map<String, ModelPart> rootChildren = new LinkedHashMap<>();
		rootChildren.put("body", body);
		rootChildren.put("ghost", ghost);
		ModelPart root = part(List.of(), rootChildren);
		named.put("root", root);
		named.put("body", body);
		named.put("head", head);
		named.put("leg", leg);
		named.put("lid", lid);
		named.put("knob", knob);
		named.put("marker", marker);
		named.put("ghost", ghost);
		named.put("tail", tail);
		return root;
	}

	private static PoseStack.Pose submitPose(boolean livingEntityFlip) {
		PoseStack stack = new PoseStack();
		stack.translate(0.5f, 1.2f, -3f);
		// mulPose(Matrix4fc) exists in every version (26.3 renamed the quaternion overload to rotate).
		stack.mulPose(new Matrix4f().rotationY(0.7f));
		if (livingEntityFlip) {
			// LivingEntityRenderer: scale(-1, -1, 1) then translate down by 1.501.
			stack.scale(-1f, -1f, 1f);
			stack.translate(0f, -1.501f, 0f);
		} else {
			stack.scale(0.9375f, 0.9375f, 0.9375f);
		}
		return stack.last();
	}

	private static List<Vertex> vanilla(ModelPart root, PoseStack.Pose pose) {
		PoseStack stack = new PoseStack();
		stack.last().set(pose);
		Recorder recorder = new Recorder();
		root.render(stack, recorder, LIGHT, OVERLAY, COLOR);
		recorder.flush();
		return recorder.vertices;
	}

	/** Emulates the instanced vertex shader on the CPU for one instance record. */
	private static List<Vertex> instanced(ModelGeometry geometry, long record, float[] uv) {
		List<Vertex> out = new ArrayList<>();
		ByteBuffer data = geometry.vertices.duplicate().order(ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < geometry.vertexCount(); i++) {
			int at = i * ModelGeometry.VERTEX_BYTES;
			float x = data.getFloat(at), y = data.getFloat(at + 4), z = data.getFloat(at + 8);
			float u = data.getFloat(at + 12), v = data.getFloat(at + 16);
			int part = data.getShort(at + 20);
			int code = data.getShort(at + 22);
			long p = record + (long) InstanceRecordLayout.partTexel(part) * InstanceRecordLayout.TEXEL_BYTES;
			if (MemoryUtil.memGetInt(p + 60) == 0) {
				continue;
			}
			float[] pos = new float[3];
			for (int r = 0; r < 3; r++) {
				long row = p + r * 16L;
				pos[r] = MemoryUtil.memGetFloat(row) * x + MemoryUtil.memGetFloat(row + 4) * y
					+ MemoryUtil.memGetFloat(row + 8) * z + MemoryUtil.memGetFloat(row + 12);
			}
			int axis = MemoryUtil.memGetInt(p + 48 + (code >> 1) * 4L);
			int normal = 0;
			for (int c = 0; c < 3; c++) {
				int b = (byte) (axis >>> (c * 8));
				normal |= (((code & 1) != 0 ? -b : b) & 0xFF) << (c * 8);
			}
			out.add(new Vertex(pos[0], pos[1], pos[2], uv[0] + uv[1] * u, uv[2] + uv[3] * v, normal));
		}
		return out;
	}

	private static void assertSameVertices(List<Vertex> expected, List<Vertex> actual) {
		assertEquals(expected.size(), actual.size(), "vertex count");
		for (int i = 0; i < expected.size(); i++) {
			Vertex e = expected.get(i), a = actual.get(i);
			float tolerance = 2e-5f * Math.max(1f, Math.abs(e.x()) + Math.abs(e.y()) + Math.abs(e.z()));
			assertEquals(e.x(), a.x(), tolerance, "x of vertex " + i);
			assertEquals(e.y(), a.y(), tolerance, "y of vertex " + i);
			assertEquals(e.z(), a.z(), tolerance, "z of vertex " + i);
			assertEquals(e.u(), a.u(), "u of vertex " + i);
			assertEquals(e.v(), a.v(), "v of vertex " + i);
			assertEquals(e.normal(), a.normal(), "normal bytes of vertex " + i);
		}
	}

	private static long capture(ModelGeometry geometry, PoseStack.Pose pose, float[] uv) {
		long record = MemoryUtil.nmemCalloc(1, InstanceRecordLayout.instanceBytes(geometry.drawableParts()));
		ModelPoseCapture.write(geometry, pose, record, COLOR, LIGHT, OVERLAY, uv);
		return record;
	}

	private static final float[] IDENTITY_UV = {0f, 1f, 0f, 1f};

	@Test
	void affineStackMatchesEveryVanillaMatrixAndPackedNormalAtDepth() {
		ModelPart child = null;
		for (int i = 39; i >= 0; i--) {
			ModelPart part = part(List.of(cube(0, 0, 0, 1, 1, 1, 0, false)),
				child == null ? Map.of() : Map.of("next", child));
			part.x = i * .125f;
			part.y = -i * .25f;
			part.z = i * .0625f;
			switch (i % 5) {
				case 1 -> part.xRot = .523f;
				case 2 -> part.yRot = -.86f;
				case 3 -> part.zRot = 1.29f;
				case 4 -> part.setRotation(.321f, -.987f, .256f);
			}
			switch (i) {
				case 4 -> part.xScale = part.yScale = part.zScale = .875f;
				case 6 -> part.xScale = -1;
				case 8 -> part.yScale = 1.25f;
				case 10 -> part.zScale = -.625f;
				case 13 -> part.xScale = part.yScale = part.zScale = -1;
			}
			child = part;
		}
		ModelGeometry geometry = ModelGeometry.bake(child);
		assertNotNull(geometry);
		for (int mode = 0; mode < 3; mode++) {
			PoseStack stack = new PoseStack();
			if (mode != 0) stack.last().set(submitPose(true));
			if (mode == 2) stack.scale(-1.5f, .75f, 1.125f);
			long record = capture(geometry, stack.last(), IDENTITY_UV);
			try {
				for (int i = 0; i < geometry.parts.length; i++) {
					stack.pushPose();
					geometry.parts[i].translateAndRotate(stack);
					long a = record + (long) InstanceRecordLayout.partTexel(i) * InstanceRecordLayout.TEXEL_BYTES;
					Matrix4f m = stack.last().pose();
					for (int row = 0; row < 3; row++) {
						for (int col = 0; col < 4; col++) {
							assertEquals(m.get(col, row), MemoryUtil.memGetFloat(a + 16 * row + 4 * col), 0.000009f,
								"pose at depth " + i);
						}
						var normal = stack.last().transformNormal(row == 0 ? 1 : 0, row == 1 ? 1 : 0,
							row == 2 ? 1 : 0, new org.joml.Vector3f());
						assertEquals(InstanceRecordLayout.packNormal(normal.x, normal.y, normal.z),
							MemoryUtil.memGetInt(a + 48 + row * 4), "packed normal at depth " + i);
					}
				}
			} finally {
				MemoryUtil.nmemFree(record);
			}
		}
	}

	@Test
	void depthFirstPartOrderMatchesModelPartRender() {
		Map<String, ModelPart> named = new LinkedHashMap<>();
		ModelPart root = testTree(named);
		ModelGeometry geometry = ModelGeometry.bake(root);
		assertNotNull(geometry);
		String[] order = {"root", "body", "head", "leg", "lid", "knob", "marker", "ghost", "tail"};
		for (int i = 0; i < order.length; i++) {
			assertEquals(named.get(order[i]), geometry.parts[i], "part " + i);
		}
		// root and marker have no cubes; every other part is drawable in the same order.
		assertArrayEquals(new int[] {-1, 0, 1, 2, 3, 4, -1, 5, 6}, geometry.drawable);
		assertEquals(9, geometry.subtreeEnd[0]);
		assertEquals(7, geometry.subtreeEnd[1]);
		assertEquals(6, geometry.subtreeEnd[4], "lid subtree holds the knob");
	}

	@Test
	void posesAndNormalsMatchVanillaForMirroredInflatedScaledHiddenAndSkippedParts() {
		for (boolean flip : new boolean[] {false, true}) {
			ModelPart root = testTree(new LinkedHashMap<>());
			ModelGeometry geometry = ModelGeometry.bake(root);
			assertNotNull(geometry);
			PoseStack.Pose pose = submitPose(flip);
			long record = capture(geometry, pose, IDENTITY_UV);
			try {
				List<Vertex> expected = vanilla(root, pose);
				assertTrue(expected.size() < geometry.vertexCount(), "hidden and skipped cubes emit nothing");
				assertSameVertices(expected, instanced(geometry, record, IDENTITY_UV));
				assertEquals(COLOR, MemoryUtil.memGetInt(record));
				assertEquals(LIGHT, MemoryUtil.memGetInt(record + 4));
				assertEquals(OVERLAY, MemoryUtil.memGetInt(record + 8));
			} finally {
				MemoryUtil.nmemFree(record);
			}
		}
	}

	@Test
	void nonUniformScaleUsesVanillasNormalizedNormals() {
		ModelPart root = testTree(new LinkedHashMap<>());
		ModelPart body = root.getChild("body");
		body.xScale = 2f;
		body.zScale = 0.5f;
		ModelGeometry geometry = ModelGeometry.bake(root);
		PoseStack.Pose pose = submitPose(false);
		long record = capture(geometry, pose, IDENTITY_UV);
		try {
			assertSameVertices(vanilla(root, pose), instanced(geometry, record, IDENTITY_UV));
		} finally {
			MemoryUtil.nmemFree(record);
		}
	}

	@Test
	void chestLidAnimationMatchesVanillaForSingleAndDoubleChests() {
		var layers = List.of(ChestModel.createSingleBodyLayer(), ChestModel.createDoubleBodyLeftLayer(),
			ChestModel.createDoubleBodyRightLayer());
		float[] sprite = {0.25f, 0.125f, 0.5f, 0.0625f};
		for (var layer : layers) {
			ChestModel model = new ChestModel(layer.bakeRoot());
			ModelGeometry geometry = ModelGeometry.bake(model.root());
			assertNotNull(geometry);
			PoseStack.Pose pose = submitPose(false);
			long closed = 0L, open = 0L;
			try {
				model.setupAnim(0f);
				List<Vertex> closedExpected = vanilla(model.root(), pose);
				closed = capture(geometry, pose, IDENTITY_UV);
				// The same model object renders the next chest: capture right after its setupAnim.
				model.setupAnim(0.8f);
				List<Vertex> openExpected = vanilla(model.root(), pose);
				open = capture(geometry, pose, sprite);
				assertSameVertices(closedExpected, instanced(geometry, closed, IDENTITY_UV));
				List<Vertex> openInstanced = instanced(geometry, open, sprite);
				assertEquals(openExpected.size(), openInstanced.size());
				for (int i = 0; i < openExpected.size(); i++) {
					Vertex e = openExpected.get(i);
					Vertex a = openInstanced.get(i);
					assertEquals(e.x(), a.x(), 2e-5f);
					assertEquals(e.y(), a.y(), 2e-5f);
					assertEquals(e.z(), a.z(), 2e-5f);
					assertEquals(e.normal(), a.normal());
					// TextureAtlasSprite.getU/getV: u0 + (u1 - u0) * u.
					assertEquals(sprite[0] + sprite[1] * e.u(), a.u());
					assertEquals(sprite[2] + sprite[3] * e.v(), a.v());
				}
				assertNotEquals(closedExpected.get(closedExpected.size() - 1), openExpected.get(openExpected.size() - 1),
					"the lid moved between the two captures");
			} finally {
				MemoryUtil.nmemFree(closed);
				MemoryUtil.nmemFree(open);
			}
		}
	}
}
