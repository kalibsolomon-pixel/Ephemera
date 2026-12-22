package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.nio.ByteOrder;
import java.util.List;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.Direction;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

import static org.joml.Math.fma;
import static org.lwjgl.system.MemoryUtil.memPutFloat;
import static org.lwjgl.system.MemoryUtil.memPutInt;
import static org.lwjgl.system.MemoryUtil.memPutShort;
import static org.lwjgl.system.MemoryUtil.memPutByte;

/**
 * Writes whole model cubes, item quads and letters straight into the vertex buffer. Minecraft makes
 * eleven calls and several checks per corner, which is most of the frame in a fight.
 *
 * <p>Every method returns false without having written anything when it cannot handle the target. The
 * positions are computed like JOML does, because glint is only drawn where its depth is exactly the
 * depth of the armor below it.
 */
public final class VertexRuns {
	private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

	/** At most three pairs inside each other. */
	private static final int MAX_TARGETS = 8;

	private VertexRuns() {}

	private static boolean accepts(VertexConsumer out, int vertices, int depth, int sprites) {
		if (out instanceof VertexRun run) return LITTLE_ENDIAN && run.ephemera$layout(vertices) != null;
		if (depth > 2) return false;
		if (out instanceof VertexRun.Pair pair) {
			return accepts(pair.ephemera$first(), vertices, depth + 1, sprites) && accepts(pair.ephemera$second(), vertices, depth + 1, sprites);
		}
		return sprites < 2 && out instanceof VertexRun.OnSprite sprite && accepts(sprite.ephemera$delegate(), vertices, depth + 1, sprites + 1);
	}

	/** Whether {@link #writeCube} can write that many vertices in total. */
	static boolean accepts(VertexConsumer out, int vertices) {
		// The same buffer can be behind several wrappers, so there has to be room for all of them.
		return vertices < 1 << 20 && accepts(out, vertices * MAX_TARGETS, 0, 0);
	}

	static boolean quadsOnly(ModelPart.Polygon[] faces) {
		for (ModelPart.Polygon face : faces) {
			if (face.vertices().length != 4) return false;
		}
		return true;
	}

	public static boolean cube(VertexConsumer out, PoseStack.Pose pose, ModelPart.Polygon[] faces, int light, int overlay, int color) {
		if (!quadsOnly(faces) || !accepts(out, faces.length * 4)) return false;
		writeCube(out, pose, 0f, 0f, 0f, faces, light, overlay, color);
		return true;
	}

	/** Only for {@link #quadsOnly} faces and a target that {@link #accepts}. */
	static void writeCube(VertexConsumer out, PoseStack.Pose pose, float dx, float dy, float dz,
			ModelPart.Polygon[] faces, int light, int overlay, int color) {
		if (faces.length == 0) return;
		writeCube(out, null, null, pose, dx, dy, dz, faces, light, overlay, ARGB.toABGR(color));
	}

	private static void writeCube(VertexConsumer out, @Nullable TextureAtlasSprite inner, @Nullable TextureAtlasSprite outer,
			PoseStack.Pose pose, float dx, float dy, float dz, ModelPart.Polygon[] faces, int light, int overlay, int abgr) {
		if (out instanceof VertexRun.Pair pair) {
			writeCube(pair.ephemera$first(), inner, outer, pose, dx, dy, dz, faces, light, overlay, abgr);
			writeCube(pair.ephemera$second(), inner, outer, pose, dx, dy, dz, faces, light, overlay, abgr);
			return;
		}
		if (out instanceof VertexRun.OnSprite sprite) {
			// The outermost one is applied first.
			if (inner == null) inner = sprite.ephemera$sprite();
			else outer = sprite.ephemera$sprite();
			writeCube(sprite.ephemera$delegate(), inner, outer, pose, dx, dy, dz, faces, light, overlay, abgr);
			return;
		}
		VertexRun run = (VertexRun) out;
		VertexRun.Layout layout = run.ephemera$layout(faces.length * 4);
		int stride = layout.stride();
		long at = run.ephemera$reserveVertices(faces.length * 4);
		Matrix4f m = pose.pose();
		float m00 = m.m00(), m01 = m.m01(), m02 = m.m02(), m10 = m.m10(), m11 = m.m11(), m12 = m.m12();
		float m20 = m.m20(), m21 = m.m21(), m22 = m.m22();
		// What PoseStack.translate does to the pose.
		float m30 = fma(m00, dx, fma(m10, dy, fma(m20, dz, m.m30())));
		float m31 = fma(m01, dx, fma(m11, dy, fma(m21, dz, m.m31())));
		float m32 = fma(m02, dx, fma(m12, dy, fma(m22, dz, m.m32())));
		Vector3f normal = new Vector3f();
		for (ModelPart.Polygon face : faces) {
			int packedNormal = layout.normal() < 0 ? 0 : normal(pose.transformNormal(face.normal(), normal));
			for (ModelPart.Vertex vertex : face.vertices()) {
				float x = vertex.worldX(), y = vertex.worldY(), z = vertex.worldZ();
				float u = vertex.u(), v = vertex.v();
				if (inner != null) {
					u = inner.getU(u);
					v = inner.getV(v);
					if (outer != null) {
						u = outer.getU(u);
						v = outer.getV(v);
					}
				}
				memPutFloat(at, fma(m00, x, fma(m10, y, fma(m20, z, m30))));
				memPutFloat(at + 4, fma(m01, x, fma(m11, y, fma(m21, z, m31))));
				memPutFloat(at + 8, fma(m02, x, fma(m12, y, fma(m22, z, m32))));
				attributes(at, layout, abgr, u, v, overlay, light, packedNormal);
				at += stride;
			}
		}
	}

	/**
	 * Item quads {@code from} to {@code to}, optionally into a glint buffer as well. Its positions must be
	 * the same to the last bit, so they are only computed once.
	 */
	public static boolean items(VertexConsumer out, @Nullable VertexConsumer glint, PoseStack.Pose pose, List<?> quads, int from, int to,
			int[] tints, int light, int overlay) {
		if (!LITTLE_ENDIAN || !(out instanceof VertexRun run)) return false;
		VertexRun.Layout layout = run.ephemera$layout((to - from) * 4);
		if (layout == null) return false;
		VertexRun glintRun = null;
		VertexRun.Layout glintLayout = null;
		if (glint != null) {
			if (glint == out || !(glint instanceof VertexRun second)) return false;
			glintRun = second;
			glintLayout = second.ephemera$layout((to - from) * 4);
			if (glintLayout == null) return false;
		}
		if (from >= to) return true;
		long at = run.ephemera$reserveVertices((to - from) * 4);
		long glintAt = glint == null ? 0L : glintRun.ephemera$reserveVertices((to - from) * 4);
		int stride = layout.stride();
		int glintStride = glint == null ? 0 : glintLayout.stride();
		Matrix4f m = pose.pose();
		float m00 = m.m00(), m01 = m.m01(), m02 = m.m02(), m10 = m.m10(), m11 = m.m11(), m12 = m.m12();
		float m20 = m.m20(), m21 = m.m21(), m22 = m.m22(), m30 = m.m30(), m31 = m.m31(), m32 = m.m32();
		Vector3f scratch = new Vector3f();
		Direction direction = null;
		int normal = 0;
		for (int i = from; i < to; i++) {
			ItemQuad quad = (ItemQuad) quads.get(i);
			float[] corners = quad.ephemera$corners();
			Direction facing = quad.ephemera$direction();
			if (facing != direction) {
				direction = facing;
				normal = normal(pose.transformNormal(facing.getUnitVec3f(), scratch));
			}
			int tint = quad.ephemera$tint();
			int abgr = tint >= 0 && tint < tints.length ? ARGB.toABGR(tints[tint]) : -1;
			int glow = quad.ephemera$light(light);
			for (int c = 0; c < 20; c += 5) {
				float x = corners[c], y = corners[c + 1], z = corners[c + 2], u = corners[c + 3], v = corners[c + 4];
				float px = fma(m00, x, fma(m10, y, fma(m20, z, m30)));
				float py = fma(m01, x, fma(m11, y, fma(m21, z, m31)));
				float pz = fma(m02, x, fma(m12, y, fma(m22, z, m32)));
				memPutFloat(at, px);
				memPutFloat(at + 4, py);
				memPutFloat(at + 8, pz);
				attributes(at, layout, abgr, u, v, overlay, glow, normal);
				at += stride;
				if (glint != null) {
					memPutFloat(glintAt, px);
					memPutFloat(glintAt + 4, py);
					memPutFloat(glintAt + 8, pz);
					attributes(glintAt, glintLayout, abgr, u, v, overlay, glow, normal);
					glintAt += glintStride;
				}
			}
		}
		return true;
	}

	/** Colors are ARGB. The last four of each group belong to the four corners. */
	public static boolean quad(VertexConsumer out, PoseStack.Pose pose, Vector3fc p0, Vector3fc p1, Vector3fc p2, Vector3fc p3,
			long uv0, long uv1, long uv2, long uv3, Direction direction, int overlay,
			int c0, int c1, int c2, int c3, int l0, int l1, int l2, int l3) {
		if (!LITTLE_ENDIAN || !(out instanceof VertexRun run)) return false;
		VertexRun.Layout layout = run.ephemera$layout(4);
		if (layout == null) return false;
		int stride = layout.stride();
		int normal = layout.normal() < 0 ? 0 : normal(pose.transformNormal(direction.getUnitVec3f(), new Vector3f()));
		Matrix4f m = pose.pose();
		long at = run.ephemera$reserveVertices(4);
		corner(at, layout, m, p0, uv0, c0, overlay, l0, normal);
		corner(at + stride, layout, m, p1, uv1, c1, overlay, l1, normal);
		corner(at + 2L * stride, layout, m, p2, uv2, c2, overlay, l2, normal);
		corner(at + 3L * stride, layout, m, p3, uv3, c3, overlay, l3, normal);
		return true;
	}

	private static void corner(long at, VertexRun.Layout layout, Matrix4fc m, Vector3fc p, long uv, int color, int overlay, int light, int normal) {
		position(at, m, p.x(), p.y(), p.z());
		attributes(at, layout, ARGB.toABGR(color), UVPair.unpackU(uv), UVPair.unpackV(uv), overlay, light, normal);
	}

	/** A letter: four corners from the top left, against the clock. */
	public static boolean glyph(VertexConsumer out, Matrix4fc m, float topLeft, float bottomLeft, float bottomRight, float topRight,
			float top, float bottom, float z, float u0, float u1, float v0, float v1, int color, int light) {
		if (!LITTLE_ENDIAN || !(out instanceof VertexRun run)) return false;
		VertexRun.Layout layout = run.ephemera$layout(4);
		// The game would complain about the missing overlay and normal.
		if (layout == null || layout.overlay() >= 0 || layout.normal() >= 0) return false;
		int stride = layout.stride();
		int abgr = ARGB.toABGR(color);
		long at = run.ephemera$reserveVertices(4);
		position(at, m, topLeft, top, z);
		attributes(at, layout, abgr, u0, v0, 0, light, 0);
		at += stride;
		position(at, m, bottomLeft, bottom, z);
		attributes(at, layout, abgr, u0, v1, 0, light, 0);
		at += stride;
		position(at, m, bottomRight, bottom, z);
		attributes(at, layout, abgr, u1, v1, 0, light, 0);
		at += stride;
		position(at, m, topRight, top, z);
		attributes(at, layout, abgr, u1, v0, 0, light, 0);
		return true;
	}

	private static void position(long at, Matrix4fc m, float x, float y, float z) {
		memPutFloat(at, fma(m.m00(), x, fma(m.m10(), y, fma(m.m20(), z, m.m30()))));
		memPutFloat(at + 4, fma(m.m01(), x, fma(m.m11(), y, fma(m.m21(), z, m.m31()))));
		memPutFloat(at + 8, fma(m.m02(), x, fma(m.m12(), y, fma(m.m22(), z, m.m32()))));
	}

	private static void attributes(long at, VertexRun.Layout layout, int abgr, float u, float v, int overlay, int light, int normal) {
		if (layout.entity()) {
			memPutInt(at + 12, abgr);
			memPutFloat(at + 16, u);
			memPutFloat(at + 20, v);
			memPutInt(at + 24, overlay);
			memPutInt(at + 28, light);
			memPutInt(at + 32, normal);
			return;
		}
		if (layout.color() >= 0) memPutInt(at + layout.color(), abgr);
		if (layout.uv() >= 0) {
			memPutFloat(at + layout.uv(), u);
			memPutFloat(at + layout.uv() + 4, v);
		}
		if (layout.overlay() >= 0) memPutInt(at + layout.overlay(), overlay);
		if (layout.light() >= 0) memPutInt(at + layout.light(), light);
		if (layout.normal() >= 0) {
			memPutShort(at + layout.normal(), (short) normal);
			memPutByte(at + layout.normal() + 2, (byte) (normal >>> 16));
		}
	}

	private static int normal(Vector3f n) {
		return signed(n.x) | signed(n.y) << 8 | signed(n.z) << 16;
	}

	private static int signed(float value) {
		return (int) (Mth.clamp(value, -1f, 1f) * 127f) & 0xFF;
	}
}
