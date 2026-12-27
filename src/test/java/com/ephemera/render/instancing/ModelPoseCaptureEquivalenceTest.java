package com.ephemera.render.instancing;

import com.ephemera.core.render.InstanceRecordLayout;
import com.mojang.blaze3d.vertex.PoseStack;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.core.Direction;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import static org.joml.Math.cosFromSin;
import static org.joml.Math.fma;
import static org.joml.Math.invsqrt;
import static org.joml.Math.sin;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Verifies capture against the reference traversal and vanilla poses. The reference comparison
 * requires identical words except for the sign of zero in the floating-point matrix elements.
 */
final class ModelPoseCaptureEquivalenceTest {
	private static final VarHandle TRUSTED;

	static {
		try {
			TRUSTED = MethodHandles.privateLookupIn(PoseStack.Pose.class, MethodHandles.lookup())
				.findVarHandle(PoseStack.Pose.class, com.ephemera.engine.common.GameNames.member("trustedNormals"), boolean.class);
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	private static ModelPart.Cube cube() {
		return new ModelPart.Cube(0, 0, -2f, -2f, -2f, 4f, 4f, 4f, 0f, 0f, 0f, false, 64f, 64f, EnumSet.allOf(Direction.class));
	}

	private static ModelPart buildHumanoidTree() {
		ModelPart hat = new ModelPart(List.of(cube()), Map.of());
		ModelPart head = new ModelPart(List.of(cube()), Map.of("hat", hat));
		ModelPart jacket = new ModelPart(List.of(cube()), Map.of());
		ModelPart body = new ModelPart(List.of(cube()), Map.of("jacket", jacket));
		ModelPart leftArm = new ModelPart(List.of(cube()), Map.of());
		ModelPart rightArm = new ModelPart(List.of(cube()), Map.of());
		ModelPart leftLeg = new ModelPart(List.of(cube()), Map.of());
		ModelPart rightLeg = new ModelPart(List.of(cube()), Map.of());
		Map<String, ModelPart> children = new LinkedHashMap<>();
		children.put("head", head);
		children.put("body", body);
		children.put("left_arm", leftArm);
		children.put("right_arm", rightArm);
		children.put("left_leg", leftLeg);
		children.put("right_leg", rightLeg);
		return new ModelPart(List.of(), children);
	}

	@Test
	void optimizedPoseCaptureMatchesReferenceAcrossFiftyThousandPoses() {
		ModelPart root = buildHumanoidTree();
		ModelGeometry geom = ModelGeometry.bake(root);
		assertNotNull(geom);
		int bytes = geom.instanceTexels() * InstanceRecordLayout.TEXEL_BYTES;
		long actualBuf = MemoryUtil.nmemAlloc(bytes);
		long refBuf = MemoryUtil.nmemAlloc(bytes);
		float[] uv = {0.0f, 1.0f, 0.0f, 1.0f};
		Random rng = new Random(0x5EED_CAFE_262L);
		try {
			PoseStack stack = new PoseStack();
			for (int iter = 0; iter < 50_000; iter++) {
				// Pre-fill both buffers with non-zero sentinel bytes to catch unwritten padding/hidden slots.
				MemoryUtil.memSet(actualBuf, 0xA5, bytes);
				MemoryUtil.memSet(refBuf, 0xA5, bytes);

				stack.pushPose();
				stack.translate((rng.nextFloat() - 0.5f) * 20f, (rng.nextFloat() - 0.5f) * 20f, (rng.nextFloat() - 0.5f) * 20f);
				int poseMode = iter % 5;
				if (poseMode == 0) {
					// Unit-scale pure rigid rotation (sameNormal == true).
					stack.mulPose(new org.joml.Matrix4f().rotationXYZ(
						(rng.nextFloat() - 0.5f) * 6.28f, (rng.nextFloat() - 0.5f) * 6.28f, (rng.nextFloat() - 0.5f) * 6.28f));
				} else if (poseMode == 1) {
					// Player-style scale(-1, -1, 1) + scale(0.9375).
					stack.scale(-1.0f, -1.0f, 1.0f);
					stack.scale(0.9375f, 0.9375f, 0.9375f);
					stack.mulPose(new org.joml.Matrix4f().rotationY((rng.nextFloat() - 0.5f) * 6.28f));
				} else if (poseMode == 2) {
					// Anisotropic scale (untrustedNormals).
					stack.scale(0.8f + rng.nextFloat() * 0.5f, 0.7f + rng.nextFloat() * 0.6f, 0.9f + rng.nextFloat() * 0.4f);
					stack.mulPose(new org.joml.Matrix4f().rotationXYZ(rng.nextFloat(), rng.nextFloat(), rng.nextFloat()));
				} else if (poseMode == 3) {
					// Identity pose (sameNormal == true).
				} else {
					// Negative uniform scale (trustedNormals, flipped normal).
					stack.scale(-1.0f, -1.0f, -1.0f);
					stack.mulPose(new org.joml.Matrix4f().rotationX(rng.nextFloat() * 3.14f));
				}

				for (ModelPart p : geom.parts) {
					p.x = (rng.nextFloat() - 0.5f) * 16f;
					p.y = (rng.nextFloat() - 0.5f) * 16f;
					p.z = (rng.nextFloat() - 0.5f) * 16f;
					int rotMask = rng.nextInt(8);
					p.xRot = (rotMask & 1) != 0 ? randomAngle(rng) : (rng.nextBoolean() ? 0.0f : -0.0f);
					p.yRot = (rotMask & 2) != 0 ? randomAngle(rng) : (rng.nextBoolean() ? 0.0f : -0.0f);
					p.zRot = (rotMask & 4) != 0 ? randomAngle(rng) : (rng.nextBoolean() ? 0.0f : -0.0f);
					if (rng.nextInt(10) == 0) {
						float s = rng.nextBoolean() ? 1.15f : -0.85f;
						p.xScale = s;
						p.yScale = rng.nextBoolean() ? s : 0.75f;
						p.zScale = s;
					} else {
						p.xScale = p.yScale = p.zScale = 1.0f;
					}
					p.visible = rng.nextInt(6) != 0;
					p.skipDraw = rng.nextInt(8) == 0;
				}

				PoseStack.Pose pose = stack.last();
				int color = rng.nextInt();
				int light = rng.nextInt();
				int overlay = rng.nextInt();
				ModelPoseCapture.write(geom, pose, actualBuf, color, light, overlay, uv);
				referenceWrite(geom, pose, refBuf, color, light, overlay, uv);

				for (int b = 0; b < bytes; b += 4) {
					int act = MemoryUtil.memGetInt(actualBuf + b);
					int exp = MemoryUtil.memGetInt(refBuf + b);
					if (act != exp) {
						// Matrix floats sit at bytes [32 + part*64 .. 32 + part*64 + 48); canonicalize -0.0f vs +0.0f
						// while still requiring exact 0-ULP bit equality on every non-zero float and every packed int.
						boolean isMatrixFloat = b >= 32 && ((b - 32) & 63) < 48;
						if (!(isMatrixFloat && Float.intBitsToFloat(act) == 0.0f && Float.intBitsToFloat(exp) == 0.0f)) {
							assertEquals(exp, act, "Mismatch at iter=" + iter + " mode=" + poseMode + " byteOffset=" + b);
						}
					}
				}
				stack.popPose();
			}
		} finally {
			MemoryUtil.nmemFree(actualBuf);
			MemoryUtil.nmemFree(refBuf);
		}
	}

	private static ModelPart buildPlayerAndMultiChildTree() {
		ModelPart hat = new ModelPart(List.of(cube()), Map.of());
		ModelPart head = new ModelPart(List.of(cube()), Map.of("hat", hat));
		ModelPart jacket = new ModelPart(List.of(cube()), Map.of());
		ModelPart body = new ModelPart(List.of(cube()), Map.of("jacket", jacket));
		ModelPart leftSleeve = new ModelPart(List.of(cube()), Map.of());
		ModelPart leftArm = new ModelPart(List.of(cube()), Map.of("left_sleeve", leftSleeve));
		ModelPart rightSleeve = new ModelPart(List.of(cube()), Map.of());
		ModelPart rightArm = new ModelPart(List.of(cube()), Map.of("right_sleeve", rightSleeve));
		ModelPart leftPants = new ModelPart(List.of(cube()), Map.of());
		ModelPart leftLeg = new ModelPart(List.of(cube()), Map.of("left_pants", leftPants));
		ModelPart rightPants = new ModelPart(List.of(cube()), Map.of());
		ModelPart rightLeg = new ModelPart(List.of(cube()), Map.of("right_pants", rightPants));
		// Also include a non-drawable leaf child and a multi-child parent with a zero-offset overlay
		ModelPart emptyAttach = new ModelPart(List.of(), Map.of());
		ModelPart singleEmptyParent = new ModelPart(List.of(cube()), Map.of("attach", emptyAttach));
		ModelPart multiChildA = new ModelPart(List.of(cube()), Map.of());
		ModelPart multiChildB = new ModelPart(List.of(cube()), Map.of());
		Map<String, ModelPart> multiKids = new LinkedHashMap<>();
		multiKids.put("a", multiChildA);
		multiKids.put("b", multiChildB);
		ModelPart multiParent = new ModelPart(List.of(cube()), multiKids);

		Map<String, ModelPart> children = new LinkedHashMap<>();
		children.put("head", head);
		children.put("body", body);
		children.put("left_arm", leftArm);
		children.put("right_arm", rightArm);
		children.put("left_leg", leftLeg);
		children.put("right_leg", rightLeg);
		children.put("single_empty", singleEmptyParent);
		children.put("multi", multiParent);
		return new ModelPart(List.of(), children);
	}

	@Test
	void playerOverlayFastPathsAndAllRotationModesMatchReferenceAndVanilla() {
		ModelPart root = buildPlayerAndMultiChildTree();
		ModelGeometry geom = ModelGeometry.bake(root);
		assertNotNull(geom);
		int bytes = geom.instanceTexels() * InstanceRecordLayout.TEXEL_BYTES;
		long actualBuf = MemoryUtil.nmemAlloc(bytes);
		long refBuf = MemoryUtil.nmemAlloc(bytes);
		float[] uv = {0.0f, 1.0f, 0.0f, 1.0f};
		Random rng = new Random(0xB3B1_7777L);
		try {
			PoseStack stack = new PoseStack();
			for (int iter = 0; iter < 50_000; iter++) {
				MemoryUtil.memSet(actualBuf, 0xA5, bytes);
				MemoryUtil.memSet(refBuf, 0xA5, bytes);

				stack.pushPose();
				// Include exact -0.0f translation edge cases on periodic iterations.
				if ((iter & 31) == 0) {
					stack.translate(-0.0f, -0.0f, -0.0f);
				} else {
					stack.translate((rng.nextFloat() - 0.5f) * 20f, (rng.nextFloat() - 0.5f) * 20f, (rng.nextFloat() - 0.5f) * 20f);
				}
				int poseMode = iter % 5;
				if (poseMode == 0) {
					stack.mulPose(new Matrix4f().rotationXYZ(
						(rng.nextFloat() - 0.5f) * 6.28f, (rng.nextFloat() - 0.5f) * 6.28f, (rng.nextFloat() - 0.5f) * 6.28f));
				} else if (poseMode == 1) {
					stack.scale(-1.0f, -1.0f, 1.0f);
					stack.scale(0.9375f, 0.9375f, 0.9375f);
					stack.mulPose(new Matrix4f().rotationY((rng.nextFloat() - 0.5f) * 6.28f));
				} else if (poseMode == 2) {
					stack.scale(0.8f + rng.nextFloat() * 0.5f, 0.7f + rng.nextFloat() * 0.6f, 0.9f + rng.nextFloat() * 0.4f);
					stack.mulPose(new Matrix4f().rotationXYZ(rng.nextFloat(), rng.nextFloat(), rng.nextFloat()));
				} else if (poseMode == 4) {
					stack.scale(-1.0f, -1.0f, -1.0f);
					stack.mulPose(new Matrix4f().rotationX(rng.nextFloat() * 3.14f));
				}

				for (int idx = 0; idx < geom.parts.length; idx++) {
					ModelPart p = geom.parts[idx];
					boolean isOverlayLeaf = geom.depth[idx] == 2;
					if (idx == 0 && rng.nextBoolean()) {
						// Standard PlayerModel zero-offset identity root
						p.x = p.y = p.z = 0.0f;
						p.xRot = p.yRot = p.zRot = 0.0f;
						p.xScale = p.yScale = p.zScale = 1.0f;
						p.visible = true;
						p.skipDraw = false;
						continue;
					}
					if (isOverlayLeaf && rng.nextInt(4) != 0) {
						// A zero-offset second skin layer inherits the parent's pose unchanged.
						p.x = rng.nextBoolean() ? 0.0f : -0.0f;
						p.y = rng.nextBoolean() ? 0.0f : -0.0f;
						p.z = rng.nextBoolean() ? 0.0f : -0.0f;
						p.xRot = p.yRot = p.zRot = 0.0f;
						p.xScale = p.yScale = p.zScale = 1.0f;
						p.visible = rng.nextInt(5) != 0;
						p.skipDraw = rng.nextInt(7) == 0;
						continue;
					}
					if (rng.nextInt(3) == 0) {
						p.x = p.y = p.z = 0.0f;
					} else {
						p.x = (rng.nextFloat() - 0.5f) * 16f;
						p.y = (rng.nextFloat() - 0.5f) * 16f;
						p.z = (rng.nextFloat() - 0.5f) * 16f;
					}
					int rotMask = rng.nextInt(8);
					p.xRot = (rotMask & 1) != 0 ? randomAngle(rng) : (rng.nextBoolean() ? 0.0f : -0.0f);
					p.yRot = (rotMask & 2) != 0 ? randomAngle(rng) : (rng.nextBoolean() ? 0.0f : -0.0f);
					p.zRot = (rotMask & 4) != 0 ? randomAngle(rng) : (rng.nextBoolean() ? 0.0f : -0.0f);
					if (rng.nextInt(8) == 0) {
						float s = rng.nextBoolean() ? 1.15f : -0.85f;
						p.xScale = s;
						p.yScale = rng.nextBoolean() ? s : 0.75f;
						p.zScale = s;
					} else {
						p.xScale = p.yScale = p.zScale = 1.0f;
					}
					p.visible = rng.nextInt(7) != 0;
					p.skipDraw = rng.nextInt(9) == 0;
				}

				PoseStack.Pose pose = stack.last();
				int color = rng.nextInt();
				int light = rng.nextInt();
				int overlay = rng.nextInt();
				ModelPoseCapture.write(geom, pose, actualBuf, color, light, overlay, uv);
				referenceWrite(geom, pose, refBuf, color, light, overlay, uv);

				if (iter < 512) {
					assertVanillaTransforms(geom, stack, actualBuf, iter);
				}
				for (int b = 0; b < bytes; b += 4) {
					int act = MemoryUtil.memGetInt(actualBuf + b);
					int exp = MemoryUtil.memGetInt(refBuf + b);
					if (act != exp) {
						boolean isMatrixFloat = b >= 32 && ((b - 32) & 63) < 48;
						if (!(isMatrixFloat && Float.intBitsToFloat(act) == 0.0f && Float.intBitsToFloat(exp) == 0.0f)) {
							assertEquals(exp, act, "Player tree mismatch at iter=" + iter + " mode=" + poseMode + " byteOffset=" + b);
						}
					}
				}
				stack.popPose();
			}
		} finally {
			MemoryUtil.nmemFree(actualBuf);
			MemoryUtil.nmemFree(refBuf);
		}
	}

	/** Walk the baked tree using Minecraft's own transforms, independently of the reference math. */
	private static void assertVanillaTransforms(ModelGeometry geom, PoseStack stack, long record, int iteration) {
		int depth = 0;
		var normal = new org.joml.Vector3f();
		for (int i = 0; i < geom.parts.length; i++) {
			while (depth > geom.depth[i]) {
				stack.popPose();
				depth--;
			}
			ModelPart part = geom.parts[i];
			if (!part.visible) {
				i = geom.subtreeEnd[i] - 1;
				continue;
			}
			stack.pushPose();
			depth++;
			part.translateAndRotate(stack);
			if (part.skipDraw || geom.drawable[i] < 0) continue;
			long address = record + (long) InstanceRecordLayout.partTexel(geom.drawable[i]) * InstanceRecordLayout.TEXEL_BYTES;
			PoseStack.Pose pose = stack.last();
			String context = "iteration " + iteration + ", part " + i;
			for (int row = 0; row < 3; row++) {
				for (int col = 0; col < 4; col++) {
					assertEquals(pose.pose().get(col, row), MemoryUtil.memGetFloat(address + 16 * row + 4 * col),
						0.000009f, context);
				}
				pose.transformNormal(row == 0 ? 1 : 0, row == 1 ? 1 : 0, row == 2 ? 1 : 0, normal);
				assertEquals(InstanceRecordLayout.packNormal(normal.x, normal.y, normal.z),
					MemoryUtil.memGetInt(address + 48 + row * 4), context);
			}
		}
		while (depth-- > 0) stack.popPose();
	}

	private static float randomAngle(Random rng) {
		int k = rng.nextInt(20);
		if (k == 0) return (float) Math.PI;
		if (k == 1) return (float) -Math.PI;
		if (k == 2) return 1e-6f;
		return (rng.nextFloat() - 0.5f) * 6.2831855f;
	}

	/** Exact unspecialized reference matching the pre-Pass-P1 ModelPoseCapture algorithm. */
	private static void referenceWrite(ModelGeometry geometry, PoseStack.Pose submitPose, long address,
			int color, int light, int overlay, float[] uv) {
		ModelPoseCapture.writeHeader(address, color, light, overlay, uv);
		float[] m = new float[22 * 16];
		Matrix4f p = submitPose.pose();
		Matrix3f n = submitPose.normal();
		m[0] = p.m00(); m[1] = p.m01(); m[2] = p.m02();
		m[3] = p.m10(); m[4] = p.m11(); m[5] = p.m12();
		m[6] = p.m20(); m[7] = p.m21(); m[8] = p.m22();
		m[9] = p.m30(); m[10] = p.m31(); m[11] = p.m32();
		m[12] = n.m00(); m[13] = n.m01(); m[14] = n.m02();
		m[15] = n.m10(); m[16] = n.m11(); m[17] = n.m12();
		m[18] = n.m20(); m[19] = n.m21(); m[20] = n.m22();
		m[21] = (boolean) TRUSTED.get(submitPose) ? 1 : 0;

		int hiddenUntil = -1;
		for (int i = 0; i < geometry.parts.length; i++) {
			int slot = geometry.drawable[i];
			ModelPart part = geometry.parts[i];
			if (i < hiddenUntil || !part.visible) {
				if (i >= hiddenUntil) hiddenUntil = geometry.subtreeEnd[i];
				if (slot >= 0) {
					long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;
					MemoryUtil.memSet(a, 0, InstanceRecordLayout.TEXELS_PER_PART * InstanceRecordLayout.TEXEL_BYTES);
				}
				continue;
			}
			int d = (geometry.depth[i] + 1) * 22;
			int par = d - 22;
			float x = part.x / 16f, y = part.y / 16f, z = part.z / 16f;
			float rx = part.xRot, ry = part.yRot, rz = part.zRot;
			if (rx == 0 && ry == 0 && rz == 0) {
				System.arraycopy(m, par, m, d, 22);
			} else {
				refRotate(m, par, d, rx, ry, rz);
				m[d + 21] = m[par + 21];
			}
			for (int r = 0; r < 3; r++) {
				int idx = par + r;
				m[d + 9 + r] = fma(m[idx], x, fma(m[idx + 3], y, fma(m[idx + 6], z, m[idx + 9])));
			}
			float sx = part.xScale, sy = part.yScale, sz = part.zScale;
			if (sx != 1 || sy != 1 || sz != 1) {
				refScale(m, d, sx, sy, sz);
				if (Math.abs(sx) == Math.abs(sy) && Math.abs(sy) == Math.abs(sz)) {
					if (sx < 0 || sy < 0 || sz < 0) refScale(m, d + 12, Math.signum(sx), Math.signum(sy), Math.signum(sz));
				} else {
					refScale(m, d + 12, 1f / sx, 1f / sy, 1f / sz);
					m[d + 21] = 0;
				}
			}
			if (slot >= 0) {
				long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;
				if (part.skipDraw) {
					MemoryUtil.memSet(a, 0, InstanceRecordLayout.TEXELS_PER_PART * InstanceRecordLayout.TEXEL_BYTES);
				} else {
					for (int r = 0; r < 3; r++) {
						int idx = d + r;
						long row = a + 16L * r;
						MemoryUtil.memPutFloat(row, m[idx]);
						MemoryUtil.memPutFloat(row + 4, m[idx + 3]);
						MemoryUtil.memPutFloat(row + 8, m[idx + 6]);
						MemoryUtil.memPutFloat(row + 12, m[idx + 9]);
						int ni = d + 12 + 3 * r;
						float nx = m[ni], ny = m[ni + 1], nz = m[ni + 2];
						if (m[d + 21] == 0) {
							float inv = invsqrt(fma(nx, nx, fma(ny, ny, nz * nz)));
							nx *= inv; ny *= inv; nz *= inv;
						}
						MemoryUtil.memPutInt(a + 48 + 4L * r, InstanceRecordLayout.packNormal(nx, ny, nz));
					}
					MemoryUtil.memPutInt(a + 60, 1);
				}
			}
		}
	}

	private static void refScale(float[] m, int d, float x, float y, float z) {
		for (int i = d; i < d + 3; i++) {
			m[i] *= x;
			m[i + 3] *= y;
			m[i + 6] *= z;
		}
	}

	private static void refRotate(float[] m, int p, int d, float rx, float ry, float rz) {
		if (ry == 0 && rz == 0) {
			refAxis(m, p, d, 0, 3, 6, rx);
		} else if (rx == 0 && rz == 0) {
			refAxis(m, p, d, 3, 6, 0, ry);
		} else if (rx == 0 && ry == 0) {
			refAxis(m, p, d, 6, 0, 3, rz);
		} else {
			float sx = sin(rx * 0.5f), cx = cosFromSin(sx, rx * 0.5f);
			float sy = sin(ry * 0.5f), cy = cosFromSin(sy, ry * 0.5f);
			float sz = sin(rz * 0.5f), cz = cosFromSin(sz, rz * 0.5f);
			float w = cx * (cy * cz) + sx * (sy * sz);
			float x = sx * (cy * cz) - cx * (sy * sz);
			float y = cx * (sy * cz) + sx * (cy * sz);
			float z = cx * (cy * sz) - sx * (sy * cz);
			float ww = w * w, xx = x * x, yy = y * y, zz = z * z;
			float xy = 2 * (x * y), yz = 2 * (y * z), xz = 2 * (x * z);
			float xw = 2 * (x * w), yw = 2 * (y * w), zw = 2 * (z * w);
			float a = ww + xx - zz - yy, b = xy + zw, c = xz - yw;
			float e = xy - zw, f = yy - zz + ww - xx, g = yz + xw;
			float h = yw + xz, j = yz - xw, k = zz - yy - xx + ww;
			for (int base = 0; base <= 12; base += 12) {
				for (int i = base; i < base + 3; i++) {
					float u = m[p + i], v = m[p + i + 3], r = m[p + i + 6];
					m[d + i] = u * a + v * b + r * c;
					m[d + i + 3] = u * e + v * f + r * g;
					m[d + i + 6] = u * h + v * j + r * k;
				}
			}
		}
	}

	private static void refAxis(float[] m, int p, int d, int fixed, int a, int b, float angle) {
		float half = angle * 0.5f;
		float s = sin(half), c = cosFromSin(s, half);
		float sum = c * c + s * s, cos = c * c - s * s, sin = 2 * (s * c);
		for (int base = 0; base <= 12; base += 12) {
			for (int i = base; i < base + 3; i++) {
				float u = m[p + i + a], v = m[p + i + b];
				m[d + i + fixed] = m[p + i + fixed] * sum;
				m[d + i + a] = u * cos + v * sin;
				m[d + i + b] = v * cos - u * sin;
			}
		}
	}
}
