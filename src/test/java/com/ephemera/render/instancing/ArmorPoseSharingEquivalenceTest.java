package com.ephemera.render.instancing;

import static org.junit.jupiter.api.Assertions.*;

import com.ephemera.core.render.InstanceRecordLayout;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.core.Direction;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Verifies exact 0-ULP equivalence of:
 * 1. {@link ModelPoseCapture#writeWithShare} (exact-value humanoid body-to-armor pose sharing across
 *    head, hat, body, right_arm, left_arm, right_leg, left_leg, including hidden parts, skipDraw,
 *    mismatched pivots/baby offsets, and untrusted normals).
 * 2. {@link ModelPoseCapture#writeSinglePose} (96-byte single-part item instancing record vs
 *    1-part identity-root {@link ModelPoseCapture#write}).
 */
class ArmorPoseSharingEquivalenceTest {
	private static ModelPart.Cube unitCube() {
		return new ModelPart.Cube(0, 0, -2.0f, -2.0f, -2.0f, 4.0f, 4.0f, 4.0f, 0.0f, 0.0f, 0.0f, false, 64.0f, 64.0f,
			EnumSet.allOf(Direction.class));
	}

	private static ModelPart leafPart() {
		return new ModelPart(List.of(unitCube()), Collections.emptyMap());
	}

	private static ModelPart buildPlayerTree(Map<String, ModelPart> out) {
		ModelPart hat = leafPart();
		ModelPart head = new ModelPart(List.of(unitCube()), Map.of("hat", hat));
		ModelPart jacket = leafPart();
		ModelPart body = new ModelPart(List.of(unitCube()), Map.of("jacket", jacket));
		ModelPart rSleeve = leafPart();
		ModelPart rArm = new ModelPart(List.of(unitCube()), Map.of("right_sleeve", rSleeve));
		ModelPart lSleeve = leafPart();
		ModelPart lArm = new ModelPart(List.of(unitCube()), Map.of("left_sleeve", lSleeve));
		ModelPart rPants = leafPart();
		ModelPart rLeg = new ModelPart(List.of(unitCube()), Map.of("right_pants", rPants));
		ModelPart lPants = leafPart();
		ModelPart lLeg = new ModelPart(List.of(unitCube()), Map.of("left_pants", lPants));
		LinkedHashMap<String, ModelPart> children = new LinkedHashMap<>();
		children.put("head", head);
		children.put("body", body);
		children.put("right_arm", rArm);
		children.put("left_arm", lArm);
		children.put("right_leg", rLeg);
		children.put("left_leg", lLeg);
		ModelPart root = new ModelPart(Collections.emptyList(), children);
		out.put("root", root);
		out.put("head", head); out.put("hat", hat);
		out.put("body", body); out.put("jacket", jacket);
		out.put("right_arm", rArm); out.put("right_sleeve", rSleeve);
		out.put("left_arm", lArm); out.put("left_sleeve", lSleeve);
		out.put("right_leg", rLeg); out.put("right_pants", rPants);
		out.put("left_leg", lLeg); out.put("left_pants", lPants);
		return root;
	}

	private static ModelPart buildArmorTree(Map<String, ModelPart> out) {
		ModelPart hat = leafPart();
		ModelPart head = new ModelPart(List.of(unitCube()), Map.of("hat", hat));
		ModelPart body = leafPart();
		ModelPart rArm = leafPart();
		ModelPart lArm = leafPart();
		ModelPart rLeg = leafPart();
		ModelPart lLeg = leafPart();
		LinkedHashMap<String, ModelPart> children = new LinkedHashMap<>();
		children.put("head", head);
		children.put("body", body);
		children.put("right_arm", rArm);
		children.put("left_arm", lArm);
		children.put("right_leg", rLeg);
		children.put("left_leg", lLeg);
		ModelPart root = new ModelPart(Collections.emptyList(), children);
		out.put("root", root);
		out.put("head", head); out.put("hat", hat);
		out.put("body", body);
		out.put("right_arm", rArm);
		out.put("left_arm", lArm);
		out.put("right_leg", rLeg);
		out.put("left_leg", lLeg);
		return root;
	}

	private static void copyTransform(ModelPart src, ModelPart dst) {
		dst.x = src.x; dst.y = src.y; dst.z = src.z;
		dst.xRot = src.xRot; dst.yRot = src.yRot; dst.zRot = src.zRot;
		dst.xScale = src.xScale; dst.yScale = src.yScale; dst.zScale = src.zScale;
	}

	private static void randomizePart(Random rng, ModelPart p, boolean allowScale) {
		p.x = (rng.nextFloat() - 0.5f) * 24.0f;
		p.y = (rng.nextFloat() - 0.5f) * 24.0f;
		p.z = (rng.nextFloat() - 0.5f) * 24.0f;
		int rotMode = rng.nextInt(5);
		p.xRot = rotMode == 0 ? 0.0f : (rng.nextFloat() - 0.5f) * 6.2831855f;
		p.yRot = (rotMode <= 2) ? 0.0f : (rng.nextFloat() - 0.5f) * 6.2831855f;
		p.zRot = (rotMode == 0 || rotMode == 1 || rotMode == 3) ? 0.0f : (rng.nextFloat() - 0.5f) * 6.2831855f;
		if (allowScale && rng.nextInt(4) == 0) {
			p.xScale = 0.5f + rng.nextFloat();
			p.yScale = 0.5f + rng.nextFloat();
			p.zScale = 0.5f + rng.nextFloat();
		} else {
			p.xScale = 1.0f; p.yScale = 1.0f; p.zScale = 1.0f;
		}
		p.visible = true;
		p.skipDraw = false;
	}

	private static PoseStack.Pose randomSubmitPose(Random rng) {
		PoseStack stack = new PoseStack();
		stack.translate((rng.nextFloat() - 0.5f) * 40.0f, (rng.nextFloat() - 0.5f) * 20.0f, (rng.nextFloat() - 0.5f) * 40.0f);
		Matrix4f rot = new Matrix4f().rotationYXZ(
			(rng.nextFloat() - 0.5f) * 6.2831855f,
			(rng.nextFloat() - 0.5f) * 3.1415927f,
			(rng.nextFloat() - 0.5f) * 6.2831855f);
		stack.mulPose(rot);
		if (rng.nextInt(3) == 0) {
			// Anisotropic scale produces trustedNormals = false.
			stack.scale(0.8f + rng.nextFloat() * 0.5f, 0.7f + rng.nextFloat() * 0.6f, 0.9f + rng.nextFloat() * 0.4f);
		}
		return stack.last();
	}

	@Test
	void sharedArmorPosesAreBitIdenticalAcrossTenThousandRandomizedPoses() {
		Map<String, ModelPart> playerParts = new LinkedHashMap<>();
		Map<String, ModelPart> armorParts = new LinkedHashMap<>();
		ModelGeometry playerGeom = ModelGeometry.bake(buildPlayerTree(playerParts));
		ModelGeometry armorGeom = ModelGeometry.bake(buildArmorTree(armorParts));
		assertNotNull(playerGeom);
		assertNotNull(armorGeom);
		assertTrue(playerGeom.hasSemanticLimbs);
		assertTrue(armorGeom.hasSemanticLimbs);

		long playerBytes = (long) playerGeom.instanceTexels() * InstanceRecordLayout.TEXEL_BYTES;
		long armorBytes = (long) armorGeom.instanceTexels() * InstanceRecordLayout.TEXEL_BYTES;
		long refBuf = MemoryUtil.nmemAlloc(armorBytes);
		ModelInstancing.Batch playerBatch = new ModelInstancing.Batch();
		ModelInstancing.Batch armorBatch = new ModelInstancing.Batch();
		HumanoidPoseShare sharePool = new HumanoidPoseShare();
		Random rng = new Random(0x5EED_A123L);
		float[] uvBase = {0.0f, 1.0f, 0.0f, 1.0f};
		float[] uvTrim = {0.25f, 0.5f, 0.125f, 0.25f};
		String[] sharedNames = {"root", "head", "hat", "body", "right_arm", "left_arm", "right_leg", "left_leg"};

		try {
			for (int iter = 0; iter < 10_000; iter++) {
				sharePool.clear();
				playerBatch.clear();
				armorBatch.clear();
				PoseStack.Pose submitPose = randomSubmitPose(rng);
				boolean trusted = ModelPoseCapture.isPoseTrusted(submitPose);

				for (Map.Entry<String, ModelPart> pe : playerParts.entrySet()) {
					String name = pe.getKey();
					ModelPart p = pe.getValue();
					if (("hat".equals(name) || "jacket".equals(name) || name.endsWith("_sleeve") || name.endsWith("_pants"))
							&& rng.nextBoolean()) {
						// Zero-offset identity overlay child (realistic PlayerModel skin layer)
						p.x = 0.0f; p.y = 0.0f; p.z = 0.0f;
						p.xRot = 0.0f; p.yRot = 0.0f; p.zRot = 0.0f;
						p.xScale = 1.0f; p.yScale = 1.0f; p.zScale = 1.0f;
						p.visible = rng.nextInt(5) != 0;
						p.skipDraw = rng.nextInt(7) == 0;
					} else {
						randomizePart(rng, p, true);
					}
				}
				for (String name : sharedNames) {
					copyTransform(playerParts.get(name), armorParts.get(name));
				}

				// Deliberately vary armor visibility, skipDraw, and occasional mismatched pivots (baby/custom)
				int slotCase = iter & 3;
				armorParts.get("head").visible = (slotCase == 0);
				armorParts.get("head").skipDraw = (slotCase == 0) && rng.nextInt(6) == 0;
				armorParts.get("hat").visible = (slotCase == 0) && rng.nextBoolean();
				armorParts.get("hat").skipDraw = rng.nextInt(5) == 0;
				armorParts.get("body").visible = (slotCase == 1 || slotCase == 2);
				armorParts.get("right_arm").visible = (slotCase == 1);
				armorParts.get("left_arm").visible = (slotCase == 1);
				armorParts.get("right_leg").visible = (slotCase == 2 || slotCase == 3);
				armorParts.get("left_leg").visible = (slotCase == 2 || slotCase == 3);
				armorParts.get("body").skipDraw = rng.nextInt(6) == 0;
				if (rng.nextInt(8) == 0) {
					// Mismatched limb transform must fall back per-part and still match reference bit-for-bit.
					armorParts.get("right_arm").x += 0.5f;
				}
				if (rng.nextInt(12) == 0) {
					// Mismatched root transform must disable sharing cleanly and still match bit-for-bit.
					armorParts.get("root").y += 1.0f;
				}

				Object state = new Object();
				HumanoidPoseShare.Entry entry = sharePool.lookupOrAllocate(state, submitPose, trusted);
				assertNotNull(entry);

				// 1. Capture player body (records donor limbs into share entry).
				long pAddr = playerBatch.data.reserve(playerBytes);
				ModelPoseCapture.writeWithShare(playerGeom, submitPose, pAddr, 0xFFFFFFFF, 0x00F000F0, 0, uvBase,
					playerBatch.data, pAddr - playerBatch.data.address(), entry);

				// 2. Capture armor piece using shared pose entry.
				long aAddr = armorBatch.data.reserve(armorBytes);
				int armorColor = 0xFF000000 | rng.nextInt(0x01000000);
				int armorLight = rng.nextInt(0x00F000F0);
				int armorOverlay = rng.nextInt(0x000A000A);
				ModelPoseCapture.writeWithShare(armorGeom, submitPose, aAddr, armorColor, armorLight, armorOverlay, uvTrim,
					armorBatch.data, aAddr - armorBatch.data.address(), entry);

				// 3. Reference standalone capture with zero sharing.
				ModelPoseCapture.write(armorGeom, submitPose, refBuf, armorColor, armorLight, armorOverlay, uvTrim);

				// 4. Bit-for-bit equality across every byte of header + all part records!
				for (long off = 0; off < armorBytes; off += 4L) {
					int expected = MemoryUtil.memGetInt(refBuf + off);
					int actual = MemoryUtil.memGetInt(aAddr + off);
					assertEquals(expected, actual, "Mismatch at iter=" + iter + " byteOff=" + off);
				}
			}
		} finally {
			MemoryUtil.nmemFree(refBuf);
			playerBatch.free();
			armorBatch.free();
		}
	}

	@Test
	void writeSinglePoseMatchesOnePartIdentityTreeBitForBit() {
		ModelPart root = leafPart();
		ModelGeometry geom = ModelGeometry.bake(root);
		assertNotNull(geom);
		assertEquals(6, geom.instanceTexels());
		long bytes = 6L * InstanceRecordLayout.TEXEL_BYTES;
		long refBuf = MemoryUtil.nmemAlloc(bytes);
		long singleBuf = MemoryUtil.nmemAlloc(bytes);
		Random rng = new Random(0x17E4_0001L);
		float[] uv = {0.0f, 1.0f, 0.0f, 1.0f};
		try {
			for (int iter = 0; iter < 2_000; iter++) {
				PoseStack.Pose pose = randomSubmitPose(rng);
				int color = 0xFF000000 | rng.nextInt(0x01000000);
				int light = rng.nextInt(0x00F000F0);
				int overlay = rng.nextInt(0x000A000A);
				ModelPoseCapture.write(geom, pose, refBuf, color, light, overlay, uv);
				ModelPoseCapture.writeSinglePose(pose, singleBuf, color, light, overlay);
				for (long off = 0; off < bytes; off += 4L) {
					assertEquals(MemoryUtil.memGetInt(refBuf + off), MemoryUtil.memGetInt(singleBuf + off),
						"Single-pose mismatch at iter=" + iter + " off=" + off);
				}
			}
		} finally {
			MemoryUtil.nmemFree(refBuf);
			MemoryUtil.nmemFree(singleBuf);
		}
	}

	@Test
	void threeModelHatSharingRejectsMismatchedParentHeadAndSharesMatchingParentHead() {
		checkThreeModelHatSharing(false);
		checkThreeModelHatSharing(true);
	}

	private static void checkThreeModelHatSharing(boolean identityOverlay) {
		Map<String, ModelPart> partsA = new LinkedHashMap<>();
		Map<String, ModelPart> partsB = new LinkedHashMap<>();
		Map<String, ModelPart> partsC = new LinkedHashMap<>();
		ModelGeometry geomA = ModelGeometry.bake(buildArmorTree(partsA));
		ModelGeometry geomB = ModelGeometry.bake(buildArmorTree(partsB));
		ModelGeometry geomC = ModelGeometry.bake(buildArmorTree(partsC));
		assertNotNull(geomA);
		assertNotNull(geomB);
		assertNotNull(geomC);

		long bytes = (long) geomA.instanceTexels() * InstanceRecordLayout.TEXEL_BYTES;
		long refC = MemoryUtil.nmemAlloc(bytes);
		ModelInstancing.Batch batchA = new ModelInstancing.Batch();
		ModelInstancing.Batch batchB = new ModelInstancing.Batch();
		ModelInstancing.Batch batchC = new ModelInstancing.Batch();
		HumanoidPoseShare sharePool = new HumanoidPoseShare();
		float[] uv = {0.0f, 1.0f, 0.0f, 1.0f};
		Random rng = new Random(0x3A7_0001L);

		try {
			// Case 1: Model A records head H1 with hat hidden; Model B has DIFFERENT head H2 with visible hat;
			// Model C has head H1 with same local hat as B. Model C MUST NOT reuse B's H2-transformed hat!
			PoseStack.Pose submitPose = randomSubmitPose(rng);
			boolean trusted = ModelPoseCapture.isPoseTrusted(submitPose);
			for (ModelPart p : partsA.values()) randomizePart(rng, p, false);
			for (String k : List.of("root", "head", "hat", "body", "right_arm", "left_arm", "right_leg", "left_leg")) {
				copyTransform(partsA.get(k), partsB.get(k));
				copyTransform(partsA.get(k), partsC.get(k));
			}
			// A: head H1 visible, hat hidden.
			partsA.get("head").xRot = 0.25f;
			partsA.get("head").yRot = -0.35f;
			partsA.get("hat").visible = false;
			// B: different head H2 visible, hat visible with local transform T_hat.
			partsB.get("head").xRot = -0.95f;
			partsB.get("head").yRot = 1.15f;
			partsB.get("hat").visible = true;
			ModelPart hat = partsB.get("hat");
			if (identityOverlay) {
				// Verify head and hat transforms even when no donor hat exists yet.
				hat.x = hat.y = hat.z = 0.0f;
				hat.xRot = hat.yRot = hat.zRot = 0.0f;
			} else {
				hat.x = 1.5f;
				hat.yRot = 0.2f;
			}
			// C: head H1 (matches A!) visible, hat visible with same local transform T_hat as B.
			partsC.get("head").xRot = 0.25f;
			partsC.get("head").yRot = -0.35f;
			partsC.get("hat").visible = true;
			copyTransform(hat, partsC.get("hat"));

			HumanoidPoseShare.Entry entry = sharePool.lookupOrAllocate(new Object(), submitPose, trusted);
			assertNotNull(entry);
			long addrA = batchA.data.reserve(bytes);
			ModelPoseCapture.writeWithShare(geomA, submitPose, addrA, -1, 0x00F000F0, 0, uv,
				batchA.data, addrA - batchA.data.address(), entry);
			assertTrue((entry.presentMask & (1 << 1)) != 0, "Model A must record donor head H1");
			assertEquals(0, entry.presentMask & (1 << 2), "Hidden hat on Model A must not record donor hat");

			long addrB = batchB.data.reserve(bytes);
			ModelPoseCapture.writeWithShare(geomB, submitPose, addrB, -1, 0x00F000F0, 0, uv,
				batchB.data, addrB - batchB.data.address(), entry);
			assertEquals(0, entry.presentMask & (1 << 2), "Model B with mismatched head H2 must NOT publish donor hat");

			long addrC = batchC.data.reserve(bytes);
			ModelPoseCapture.writeWithShare(geomC, submitPose, addrC, -1, 0x00F000F0, 0, uv,
				batchC.data, addrC - batchC.data.address(), entry);
			assertTrue((entry.presentMask & (1 << 2)) != 0, "Model C with matching head H1 may safely publish donor hat");

			ModelPoseCapture.write(geomC, submitPose, refC, -1, 0x00F000F0, 0, uv);
			for (long off = 0; off < bytes; off += 4L) {
				assertEquals(MemoryUtil.memGetInt(refC + off), MemoryUtil.memGetInt(addrC + off),
					"Three-model mismatched-head hat mismatch at byteOff=" + off);
			}

			// Case 2: Model B DOES match head H1 -> publishes donor hat -> Model C reuses it bit-identically.
			sharePool.clear();
			batchA.clear(); batchB.clear(); batchC.clear();
			copyTransform(partsA.get("head"), partsB.get("head"));
			HumanoidPoseShare.Entry entry2 = sharePool.lookupOrAllocate(new Object(), submitPose, trusted);
			assertNotNull(entry2);
			long a2 = batchA.data.reserve(bytes);
			ModelPoseCapture.writeWithShare(geomA, submitPose, a2, -1, 0x00F000F0, 0, uv,
				batchA.data, a2 - batchA.data.address(), entry2);
			long b2 = batchB.data.reserve(bytes);
			ModelPoseCapture.writeWithShare(geomB, submitPose, b2, -1, 0x00F000F0, 0, uv,
				batchB.data, b2 - batchB.data.address(), entry2);
			assertTrue((entry2.presentMask & (1 << 2)) != 0, "Model B matching head H1 should publish donor hat");
			long c2 = batchC.data.reserve(bytes);
			ModelPoseCapture.writeWithShare(geomC, submitPose, c2, -1, 0x00F000F0, 0, uv,
				batchC.data, c2 - batchC.data.address(), entry2);
			for (long off = 0; off < bytes; off += 4L) {
				assertEquals(MemoryUtil.memGetInt(refC + off), MemoryUtil.memGetInt(c2 + off),
					"Three-model matching-head hat mismatch at byteOff=" + off);
			}
		} finally {
			MemoryUtil.nmemFree(refC);
			batchA.free();
			batchB.free();
			batchC.free();
		}
	}
}
