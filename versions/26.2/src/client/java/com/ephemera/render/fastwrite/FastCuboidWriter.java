package com.ephemera.render.fastwrite;

import com.ephemera.core.render.VertexPacking;
import com.ephemera.render.fastwrite.FastVertexBuffer.SpriteExpander;
import com.ephemera.render.fastwrite.FastVertexTransforms.PoseAccess;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import java.util.RandomAccess;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;

import static java.lang.Float.floatToRawIntBits;
import static org.joml.Math.fma;
import static org.joml.Math.invsqrt;
import static org.lwjgl.system.MemoryUtil.memGetInt;
import static org.lwjgl.system.MemoryUtil.memPutInt;

public final class FastCuboidWriter {
	// Each nibble names a corner in the DOWN (0–3) or UP (4–7) face, in vanilla's face order.
	private static final int[] SIDE_CORNERS = {0x5612, 0x4523, 0x7430, 0x6701};

	private static final class CuboidScratch {
		final float[] px = new float[8];
		final float[] py = new float[8];
		final float[] pz = new float[8];
		final long[] pxy = new long[8];
		final long[] pzc = new long[8];
		final int[] normals = new int[6];
		CompiledCuboid[] partBuf = new CompiledCuboid[16];
	}

	private static final CuboidScratch RENDER_SCRATCH = new CuboidScratch();
	private static final ThreadLocal<CuboidScratch> SCRATCH = ThreadLocal.withInitial(CuboidScratch::new);
	private static volatile Thread renderThread;
	// Render-thread-only per-frame validation stamp for pure vanilla ModelFeatureRenderer scopes (never 0).
	private static long vanillaModelFrameCounter = 1L;
	private static long activeVanillaModelFrameId;

	public static void beginFrame() {
		long next = vanillaModelFrameCounter + 1L;
		vanillaModelFrameCounter = next == 0L ? 1L : next;
	}

	public static boolean isOnRenderThread() {
		Thread cur = Thread.currentThread();
		if (cur == renderThread) {
			return true;
		}
		if (renderThread == null && com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) {
			renderThread = cur;
			return true;
		}
		return false;
	}

	public static long enterVanillaModelScope() {
		if (!isOnRenderThread()) {
			return 0L;
		}
		long prev = activeVanillaModelFrameId;
		activeVanillaModelFrameId = vanillaModelFrameCounter;
		return prev;
	}

	public static long clearVanillaModelScope() {
		if (!isOnRenderThread()) {
			return 0L;
		}
		long prev = activeVanillaModelFrameId;
		activeVanillaModelFrameId = 0L;
		return prev;
	}

	public static void exitVanillaModelScope(long prev) {
		if (Thread.currentThread() == renderThread) {
			activeVanillaModelFrameId = prev;
		}
	}

	private static CuboidScratch scratch() {
		Thread cur = Thread.currentThread();
		if (cur == renderThread) {
			return RENDER_SCRATCH;
		}
		if (renderThread == null && com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) {
			renderThread = cur;
			return RENDER_SCRATCH;
		}
		return SCRATCH.get();
	}

	private FastCuboidWriter() {}

	/**
	 * Fast 3-edge-vector 8-corner L1-table path for precompiled standard {@link ModelPart.Cube}s.
	 * Zero polygon/vertex object chasing, zero per-vertex switch mispredictions, unrolled 4-corner emission.
	 */
	public static boolean writeCompiled(VertexConsumer consumer, PoseStack.Pose pose, CompiledCuboid c,
			ModelPart.Polygon[] polygons, int light, int overlay, int color) {
		long frameId = (Thread.currentThread() == renderThread) ? activeVanillaModelFrameId : 0L;
		if (!c.matchesFast(polygons, frameId)) {
			return false;
		}
		float u0 = 0.0f, du = 1.0f, v0 = 0.0f, dv = 1.0f;
		boolean remapUv = false;
		if (consumer instanceof SpriteExpander expander) {
			TextureAtlasSprite sprite = expander.ephemera$sprite();
			if (sprite == null) {
				return false;
			}
			consumer = expander.ephemera$delegate();
			u0 = sprite.getU0();
			du = sprite.getU1() - u0;
			v0 = sprite.getV0();
			dv = sprite.getV1() - v0;
			remapUv = true;
		}
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout == null || !layout.model) {
			return false;
		}
		CuboidScratch sc = scratch();
		int[] normals = sc.normals;
		if (layout.normal >= 0) {
			if (!((Object) pose instanceof PoseAccess access)) {
				return false;
			}
			boolean trusted = access.ephemera$trustedNormals();
			Matrix3f nm = pose.normal();
			int am = c.axisMask;
			if ((am & 1) != 0) {
				int pos = packAxisNormal(nm.m00(), nm.m01(), nm.m02(), trusted);
				normals[CompiledCuboid.POS_X] = pos;
				normals[CompiledCuboid.NEG_X] = FastVertexTransforms.negatePackedNormal(pos);
			}
			if ((am & 2) != 0) {
				int pos = packAxisNormal(nm.m10(), nm.m11(), nm.m12(), trusted);
				normals[CompiledCuboid.POS_Y] = pos;
				normals[CompiledCuboid.NEG_Y] = FastVertexTransforms.negatePackedNormal(pos);
			}
			if ((am & 4) != 0) {
				int pos = packAxisNormal(nm.m20(), nm.m21(), nm.m22(), trusted);
				normals[CompiledCuboid.POS_Z] = pos;
				normals[CompiledCuboid.NEG_Z] = FastVertexTransforms.negatePackedNormal(pos);
			}
		} else {
			normals[0] = 0; normals[1] = 0; normals[2] = 0;
			normals[3] = 0; normals[4] = 0; normals[5] = 0;
		}

		int faceCount = c.faceCount;
		int vertexCount = faceCount * 4;
		long address = FastVertexBuffer.reserve(builder, layout, vertexCount);
		if (address == 0) {
			return false;
		}

		// Transform 1 origin + 3 edge vectors -> derive all 8 corners into 2 L1 cache lines.
		Matrix4f m = pose.pose();
		int props = m.properties();
		float cx0, cy0, cz0, exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ;
		if ((props & Matrix4fc.PROPERTY_IDENTITY) != 0) {
			cx0 = c.x0; cy0 = c.y0; cz0 = c.z0;
			exX = c.dx; exY = 0; exZ = 0;
			eyX = 0; eyY = c.dy; eyZ = 0;
			ezX = 0; ezY = 0; ezZ = c.dz;
		} else if ((props & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
			cx0 = c.x0 + m.m30(); cy0 = c.y0 + m.m31(); cz0 = c.z0 + m.m32();
			exX = c.dx; exY = 0; exZ = 0;
			eyX = 0; eyY = c.dy; eyZ = 0;
			ezX = 0; ezY = 0; ezZ = c.dz;
		} else {
			float m00 = m.m00(), m01 = m.m01(), m02 = m.m02();
			float m10 = m.m10(), m11 = m.m11(), m12 = m.m12();
			float m20 = m.m20(), m21 = m.m21(), m22 = m.m22();
			cx0 = fma(m00, c.x0, fma(m10, c.y0, fma(m20, c.z0, m.m30())));
			cy0 = fma(m01, c.x0, fma(m11, c.y0, fma(m21, c.z0, m.m31())));
			cz0 = fma(m02, c.x0, fma(m12, c.y0, fma(m22, c.z0, m.m32())));
			exX = m00 * c.dx; exY = m01 * c.dx; exZ = m02 * c.dx;
			eyX = m10 * c.dy; eyY = m11 * c.dy; eyZ = m12 * c.dy;
			ezX = m20 * c.dz; ezY = m21 * c.dz; ezZ = m22 * c.dz;
		}
		float p1x = cx0 + exX, p1y = cy0 + exY, p1z = cz0 + exZ;
		float p2x = cx0 + eyX, p2y = cy0 + eyY, p2z = cz0 + eyZ;
		float p3x = p1x + eyX, p3y = p1y + eyY, p3z = p1z + eyZ;

		int stride = layout.stride;
		int packedColor = FastVertexBuffer.packColor(color);
		int packedLight = FastVertexBuffer.packUv(light);
		int packedOverlay = FastVertexBuffer.packUv(overlay);
		int[] cornerPacks = c.cornerPacks;
		byte[] normalCodes = c.normalCodes;

		if (layout == FastVertexLayout.ENTITY && FastVertexBuffer.LITTLE_ENDIAN) {
			long colorHi = ((long) packedColor) << 32;
			long overlayAndLight = (packedOverlay & 0xFFFFFFFFL) | ((long) packedLight << 32);
			long[] packedUvs = remapUv ? c.packedUvsRemapped(u0, du, v0, dv) : c.packedUvs;
			byte kind = c.canonicalKind;
			if (kind == CompiledCuboid.CANONICAL_UNMIRRORED_6) {
				emitCanonicalUnmirrored6Entity(address, packedUvs, cx0, cy0, cz0,
					exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ,
					colorHi, overlayAndLight,
					normals[CompiledCuboid.POS_X] & 0x00FFFFFF, normals[CompiledCuboid.NEG_X] & 0x00FFFFFF,
					normals[CompiledCuboid.POS_Y] & 0x00FFFFFF, normals[CompiledCuboid.NEG_Y] & 0x00FFFFFF,
					normals[CompiledCuboid.POS_Z] & 0x00FFFFFF, normals[CompiledCuboid.NEG_Z] & 0x00FFFFFF);
				FastVertexBuffer.finish(builder, address + 23 * 36L, 24);
				return true;
			}
			if (kind == CompiledCuboid.CANONICAL_MIRRORED_6) {
				emitCanonicalMirrored6Entity(address, packedUvs, cx0, cy0, cz0,
					exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ,
					colorHi, overlayAndLight,
					normals[CompiledCuboid.POS_X] & 0x00FFFFFF, normals[CompiledCuboid.NEG_X] & 0x00FFFFFF,
					normals[CompiledCuboid.POS_Y] & 0x00FFFFFF, normals[CompiledCuboid.NEG_Y] & 0x00FFFFFF,
					normals[CompiledCuboid.POS_Z] & 0x00FFFFFF, normals[CompiledCuboid.NEG_Z] & 0x00FFFFFF);
				FastVertexBuffer.finish(builder, address + 23 * 36L, 24);
				return true;
			}
			long[] pxy = sc.pxy, pzc = sc.pzc;
			pxy[0] = (floatToRawIntBits(cx0) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(cy0)) << 32);
			pzc[0] = (floatToRawIntBits(cz0) & 0xFFFFFFFFL) | colorHi;
			pxy[1] = (floatToRawIntBits(p1x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p1y)) << 32);
			pzc[1] = (floatToRawIntBits(p1z) & 0xFFFFFFFFL) | colorHi;
			pxy[2] = (floatToRawIntBits(p2x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p2y)) << 32);
			pzc[2] = (floatToRawIntBits(p2z) & 0xFFFFFFFFL) | colorHi;
			pxy[3] = (floatToRawIntBits(p3x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p3y)) << 32);
			pzc[3] = (floatToRawIntBits(p3z) & 0xFFFFFFFFL) | colorHi;
			pxy[4] = (floatToRawIntBits(cx0 + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(cy0 + ezY)) << 32);
			pzc[4] = (floatToRawIntBits(cz0 + ezZ) & 0xFFFFFFFFL) | colorHi;
			pxy[5] = (floatToRawIntBits(p1x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p1y + ezY)) << 32);
			pzc[5] = (floatToRawIntBits(p1z + ezZ) & 0xFFFFFFFFL) | colorHi;
			pxy[6] = (floatToRawIntBits(p2x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p2y + ezY)) << 32);
			pzc[6] = (floatToRawIntBits(p2z + ezZ) & 0xFFFFFFFFL) | colorHi;
			pxy[7] = (floatToRawIntBits(p3x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p3y + ezY)) << 32);
			pzc[7] = (floatToRawIntBits(p3z + ezZ) & 0xFFFFFFFFL) | colorHi;

			for (int f = 0, puvOff = 0; f < faceCount; f++, puvOff += 4) {
				int normal = normals[normalCodes[f]] & 0x00FFFFFF;
				int pack = cornerPacks[f];

				int i0 = pack & 7;
				FastVertexBuffer.vertexEntityPacked(address, pxy[i0], pzc[i0], packedUvs[puvOff], overlayAndLight, normal);
				address += stride;

				int i1 = (pack >>> 4) & 7;
				FastVertexBuffer.vertexEntityPacked(address, pxy[i1], pzc[i1], packedUvs[puvOff + 1], overlayAndLight, normal);
				address += stride;

				int i2 = (pack >>> 8) & 7;
				FastVertexBuffer.vertexEntityPacked(address, pxy[i2], pzc[i2], packedUvs[puvOff + 2], overlayAndLight, normal);
				address += stride;

				int i3 = (pack >>> 12) & 7;
				FastVertexBuffer.vertexEntityPacked(address, pxy[i3], pzc[i3], packedUvs[puvOff + 3], overlayAndLight, normal);
				address += stride;
			}
			FastVertexBuffer.finish(builder, address - stride, vertexCount);
			return true;
		}

		float[] px = sc.px, py = sc.py, pz = sc.pz;
		px[0] = cx0;        py[0] = cy0;        pz[0] = cz0;
		px[1] = p1x;        py[1] = p1y;        pz[1] = p1z;
		px[2] = p2x;        py[2] = p2y;        pz[2] = p2z;
		px[3] = p3x;        py[3] = p3y;        pz[3] = p3z;
		px[4] = cx0 + ezX;  py[4] = cy0 + ezY;  pz[4] = cz0 + ezZ;
		px[5] = p1x + ezX;  py[5] = p1y + ezY;  pz[5] = p1z + ezZ;
		px[6] = p2x + ezX;  py[6] = p2y + ezY;  pz[6] = p2z + ezZ;
		px[7] = p3x + ezX;  py[7] = p3y + ezY;  pz[7] = p3z + ezZ;
		float[] uvs = c.uvs;

		if (layout == FastVertexLayout.ENTITY && !remapUv) {
			for (int f = 0, uvOff = 0; f < faceCount; f++, uvOff += 8) {
				int normal = normals[normalCodes[f]];
				int pack = cornerPacks[f];

				int i0 = pack & 7;
				FastVertexBuffer.position(address, px[i0], py[i0], pz[i0]);
				FastVertexBuffer.attributesEntity(address, packedColor, uvs[uvOff], uvs[uvOff + 1], packedOverlay, packedLight, normal);
				address += stride;

				int i1 = (pack >>> 4) & 7;
				FastVertexBuffer.position(address, px[i1], py[i1], pz[i1]);
				FastVertexBuffer.attributesEntity(address, packedColor, uvs[uvOff + 2], uvs[uvOff + 3], packedOverlay, packedLight, normal);
				address += stride;

				int i2 = (pack >>> 8) & 7;
				FastVertexBuffer.position(address, px[i2], py[i2], pz[i2]);
				FastVertexBuffer.attributesEntity(address, packedColor, uvs[uvOff + 4], uvs[uvOff + 5], packedOverlay, packedLight, normal);
				address += stride;

				int i3 = (pack >>> 12) & 7;
				FastVertexBuffer.position(address, px[i3], py[i3], pz[i3]);
				FastVertexBuffer.attributesEntity(address, packedColor, uvs[uvOff + 6], uvs[uvOff + 7], packedOverlay, packedLight, normal);
				address += stride;
			}
			FastVertexBuffer.finish(builder, address - stride, vertexCount);
			return true;
		}

		boolean isEntity = layout == FastVertexLayout.ENTITY;
		for (int f = 0, uvOff = 0; f < faceCount; f++, uvOff += 8) {
			int normal = normals[normalCodes[f]];
			int pack = cornerPacks[f];
			for (int corner = 0; corner < 4; corner++, address += stride) {
				int idx = (pack >>> (corner * 4)) & 7;
				FastVertexBuffer.position(address, px[idx], py[idx], pz[idx]);
				float u = uvs[uvOff + corner * 2];
				float v = uvs[uvOff + corner * 2 + 1];
				if (remapUv) {
					u = fma(u, du, u0);
					v = fma(v, dv, v0);
				}
				if (isEntity) {
					FastVertexBuffer.attributesEntity(address, packedColor, u, v, packedOverlay, packedLight, normal);
				} else {
					FastVertexBuffer.attributes(address, layout, packedColor, u, v, packedLight, packedOverlay, normal);
				}
			}
		}
		FastVertexBuffer.finish(builder, address - stride, vertexCount);
		return true;
	}

	/**
	 * Batched per-{@link ModelPart} emission hoisting consumer unwrap, layout validation, scratch
	 * acquisition, packed axis normals, and a single {@link FastVertexBuffer#reserve} across all
	 * compiled cubes in {@code cubes}. Validates every cube before reserving anything; returns
	 * {@code false} to fall back cleanly to vanilla's per-cube {@code Cube.compile} loop if any
	 * cube is subclassed, uncompiled, or mutated.
	 */
	public static boolean writeCompiledPart(VertexConsumer consumer, PoseStack.Pose pose,
			List<ModelPart.Cube> cubes, int light, int overlay, int color) {
		return writeCompiledPartImpl(consumer, pose, cubes, false, 0.0f, 0.0f, 0.0f, light, overlay, color);
	}

	/**
	 * Zero-push leaf {@link ModelPart} emission applying exact {@code Matrix4f.translate(offX, offY, offZ)}
	 * FMA math on top of {@code pose} without mutating or pushing/popping the {@link PoseStack}.
	 */
	public static boolean writeCompiledPartOffset(VertexConsumer consumer, PoseStack.Pose pose,
			List<ModelPart.Cube> cubes, float offX, float offY, float offZ, int light, int overlay, int color) {
		return writeCompiledPartImpl(consumer, pose, cubes, true, offX, offY, offZ, light, overlay, color);
	}

	private static boolean writeCompiledPartImpl(VertexConsumer consumer, PoseStack.Pose pose,
			List<ModelPart.Cube> cubes, boolean hasOffset, float offX, float offY, float offZ,
			int light, int overlay, int color) {
		if (!(cubes instanceof RandomAccess)) {
			return false;
		}
		int cubeCount = cubes.size();
		if (cubeCount == 0) {
			return true;
		}
		float u0 = 0.0f, du = 1.0f, v0 = 0.0f, dv = 1.0f;
		boolean remapUv = false;
		if (consumer instanceof SpriteExpander expander) {
			TextureAtlasSprite sprite = expander.ephemera$sprite();
			if (sprite == null) {
				return false;
			}
			consumer = expander.ephemera$delegate();
			u0 = sprite.getU0();
			du = sprite.getU1() - u0;
			v0 = sprite.getV0();
			dv = sprite.getV1() - v0;
			remapUv = true;
		}
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout == null || !layout.model) {
			return false;
		}
		if (layout.normal >= 0 && !((Object) pose instanceof PoseAccess)) {
			return false;
		}
		if (cubeCount == 1) {
			ModelPart.Cube cube = cubes.get(0);
			if (cube == null || cube.getClass() != ModelPart.Cube.class
					|| !(cube instanceof CompiledCubeAccess access)) {
				return false;
			}
			long frameId = isOnRenderThread() ? activeVanillaModelFrameId : 0L;
			CompiledCuboid c = access.ephemera$compiledCuboid();
			if (c == null || !c.matchesFast(access.ephemera$polygons(), frameId)) {
				return false;
			}
			if (c.canonicalKind != CompiledCuboid.CANONICAL_NONE
					&& layout == FastVertexLayout.ENTITY && !remapUv && FastVertexBuffer.LITTLE_ENDIAN) {
				return writeSingleCanonicalEntity(builder, pose, c, hasOffset, offX, offY, offZ, light, overlay, color);
			}
			return writeCompiledPartGeneral(builder, layout, pose, cubes, cubeCount, c,
				hasOffset, offX, offY, offZ, remapUv, u0, du, v0, dv, light, overlay, color);
		}
		return writeCompiledPartGeneral(builder, layout, pose, cubes, cubeCount, null,
			hasOffset, offX, offY, offZ, remapUv, u0, du, v0, dv, light, overlay, color);
	}

	/**
	 * Lean zero-scratch register-only emitter for the dominant single-cube canonical 6-face entity
	 * {@link ModelPart} case (limbs, heads, torsos, chest parts). Avoids {@link CuboidScratch}
	 * array writes/reads, bounds checks, and per-face indexing loops completely.
	 */
	private static boolean writeSingleCanonicalEntity(FastBufferState builder, PoseStack.Pose pose,
			CompiledCuboid c, boolean hasOffset, float offX, float offY, float offZ,
			int light, int overlay, int color) {
		long address = FastVertexBuffer.reserve(builder, FastVertexLayout.ENTITY, 24);
		if (address == 0) {
			return false;
		}
		boolean trusted = ((PoseAccess) (Object) pose).ephemera$trustedNormals();
		Matrix3f nm = pose.normal();
		int nPosX = packAxisNormal(nm.m00(), nm.m01(), nm.m02(), trusted);
		int nNegX = FastVertexTransforms.negatePackedNormal(nPosX);
		int nPosY = packAxisNormal(nm.m10(), nm.m11(), nm.m12(), trusted);
		int nNegY = FastVertexTransforms.negatePackedNormal(nPosY);
		int nPosZ = packAxisNormal(nm.m20(), nm.m21(), nm.m22(), trusted);
		int nNegZ = FastVertexTransforms.negatePackedNormal(nPosZ);

		Matrix4f m = pose.pose();
		int props = m.properties();
		float cx0, cy0, cz0, exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ;
		if ((props & Matrix4fc.PROPERTY_IDENTITY) != 0) {
			if (hasOffset) {
				cx0 = c.x0 + offX; cy0 = c.y0 + offY; cz0 = c.z0 + offZ;
			} else {
				cx0 = c.x0; cy0 = c.y0; cz0 = c.z0;
			}
			exX = c.dx; exY = 0; exZ = 0;
			eyX = 0; eyY = c.dy; eyZ = 0;
			ezX = 0; ezY = 0; ezZ = c.dz;
		} else if ((props & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
			float m30 = m.m30(), m31 = m.m31(), m32 = m.m32();
			if (hasOffset) {
				m30 = fma(m.m00(), offX, fma(m.m10(), offY, fma(m.m20(), offZ, m30)));
				m31 = fma(m.m01(), offX, fma(m.m11(), offY, fma(m.m21(), offZ, m31)));
				m32 = fma(m.m02(), offX, fma(m.m12(), offY, fma(m.m22(), offZ, m32)));
			}
			cx0 = c.x0 + m30; cy0 = c.y0 + m31; cz0 = c.z0 + m32;
			exX = c.dx; exY = 0; exZ = 0;
			eyX = 0; eyY = c.dy; eyZ = 0;
			ezX = 0; ezY = 0; ezZ = c.dz;
		} else {
			float m00 = m.m00(), m01 = m.m01(), m02 = m.m02();
			float m10 = m.m10(), m11 = m.m11(), m12 = m.m12();
			float m20 = m.m20(), m21 = m.m21(), m22 = m.m22();
			float m30 = m.m30(), m31 = m.m31(), m32 = m.m32();
			if (hasOffset) {
				m30 = fma(m00, offX, fma(m10, offY, fma(m20, offZ, m30)));
				m31 = fma(m01, offX, fma(m11, offY, fma(m21, offZ, m31)));
				m32 = fma(m02, offX, fma(m12, offY, fma(m22, offZ, m32)));
			}
			cx0 = fma(m00, c.x0, fma(m10, c.y0, fma(m20, c.z0, m30)));
			cy0 = fma(m01, c.x0, fma(m11, c.y0, fma(m21, c.z0, m31)));
			cz0 = fma(m02, c.x0, fma(m12, c.y0, fma(m22, c.z0, m32)));
			exX = m00 * c.dx; exY = m01 * c.dx; exZ = m02 * c.dx;
			eyX = m10 * c.dy; eyY = m11 * c.dy; eyZ = m12 * c.dy;
			ezX = m20 * c.dz; ezY = m21 * c.dz; ezZ = m22 * c.dz;
		}

		long colorHi = ((long) FastVertexBuffer.packColor(color)) << 32;
		long overlayAndLight = (FastVertexBuffer.packUv(overlay) & 0xFFFFFFFFL)
			| ((long) FastVertexBuffer.packUv(light) << 32);
		if (c.canonicalKind == CompiledCuboid.CANONICAL_UNMIRRORED_6) {
			emitCanonicalUnmirrored6Entity(address, c.packedUvs, cx0, cy0, cz0,
				exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ,
				colorHi, overlayAndLight, nPosX, nNegX, nPosY, nNegY, nPosZ, nNegZ);
		} else {
			emitCanonicalMirrored6Entity(address, c.packedUvs, cx0, cy0, cz0,
				exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ,
				colorHi, overlayAndLight, nPosX, nNegX, nPosY, nNegY, nPosZ, nNegZ);
		}
		FastVertexBuffer.finish(builder, address + 23 * 36L, 24);
		return true;
	}

	/** General batched emitter handling multi-cube parts, non-canonical cubes, non-entity layouts, and UV remapping. */
	private static boolean writeCompiledPartGeneral(FastBufferState builder, FastVertexLayout layout,
			PoseStack.Pose pose, List<ModelPart.Cube> cubes, int cubeCount, CompiledCuboid singleCube,
			boolean hasOffset, float offX, float offY, float offZ,
			boolean remapUv, float u0, float du, float v0, float dv,
			int light, int overlay, int color) {
		CuboidScratch sc = scratch();
		long frameId = sc == RENDER_SCRATCH ? activeVanillaModelFrameId : 0L;
		CompiledCuboid[] partBuf = null;
		int totalVertices;
		int combinedAxisMask;
		if (singleCube != null) {
			int verts = singleCube.faceCount * 4;
			if (verts <= 0 || verts > FastVertexBuffer.MAX_VERTICES) {
				return false;
			}
			totalVertices = verts;
			combinedAxisMask = singleCube.axisMask;
		} else {
			partBuf = sc.partBuf;
			if (partBuf.length < cubeCount) {
				partBuf = new CompiledCuboid[cubeCount];
				sc.partBuf = partBuf;
			}
			totalVertices = 0;
			combinedAxisMask = 0;
			for (int i = 0; i < cubeCount; i++) {
				ModelPart.Cube cube = cubes.get(i);
				if (cube == null || cube.getClass() != ModelPart.Cube.class
						|| !(cube instanceof CompiledCubeAccess access)) {
					clearPartBuf(partBuf, i);
					return false;
				}
				CompiledCuboid c = access.ephemera$compiledCuboid();
				if (c == null || !c.matchesFast(access.ephemera$polygons(), frameId)) {
					clearPartBuf(partBuf, i);
					return false;
				}
				int verts = c.faceCount * 4;
				if (verts <= 0 || totalVertices > FastVertexBuffer.MAX_VERTICES - verts) {
					clearPartBuf(partBuf, i);
					return false;
				}
				totalVertices += verts;
				combinedAxisMask |= c.axisMask;
				partBuf[i] = c;
			}
			if (totalVertices <= 0) {
				clearPartBuf(partBuf, cubeCount);
				return false;
			}
		}
		long address = FastVertexBuffer.reserve(builder, layout, totalVertices);
		if (address == 0) {
			if (partBuf != null) {
				clearPartBuf(partBuf, cubeCount);
			}
			return false;
		}

		int[] normals = sc.normals;
		if (layout.normal >= 0) {
			boolean trusted = ((PoseAccess) (Object) pose).ephemera$trustedNormals();
			Matrix3f nm = pose.normal();
			if ((combinedAxisMask & 1) != 0) {
				int pos = packAxisNormal(nm.m00(), nm.m01(), nm.m02(), trusted);
				normals[CompiledCuboid.POS_X] = pos;
				normals[CompiledCuboid.NEG_X] = FastVertexTransforms.negatePackedNormal(pos);
			}
			if ((combinedAxisMask & 2) != 0) {
				int pos = packAxisNormal(nm.m10(), nm.m11(), nm.m12(), trusted);
				normals[CompiledCuboid.POS_Y] = pos;
				normals[CompiledCuboid.NEG_Y] = FastVertexTransforms.negatePackedNormal(pos);
			}
			if ((combinedAxisMask & 4) != 0) {
				int pos = packAxisNormal(nm.m20(), nm.m21(), nm.m22(), trusted);
				normals[CompiledCuboid.POS_Z] = pos;
				normals[CompiledCuboid.NEG_Z] = FastVertexTransforms.negatePackedNormal(pos);
			}
		} else {
			normals[0] = 0; normals[1] = 0; normals[2] = 0;
			normals[3] = 0; normals[4] = 0; normals[5] = 0;
		}

		Matrix4f m = pose.pose();
		int props = m.properties();
		boolean identity = (props & Matrix4fc.PROPERTY_IDENTITY) != 0;
		boolean translation = !identity && (props & Matrix4fc.PROPERTY_TRANSLATION) != 0;
		float m00 = 0, m01 = 0, m02 = 0, m10 = 0, m11 = 0, m12 = 0, m20 = 0, m21 = 0, m22 = 0;
		float m30 = 0, m31 = 0, m32 = 0;
		if (!identity) {
			m30 = m.m30(); m31 = m.m31(); m32 = m.m32();
			if (!translation || hasOffset) {
				m00 = m.m00(); m01 = m.m01(); m02 = m.m02();
				m10 = m.m10(); m11 = m.m11(); m12 = m.m12();
				m20 = m.m20(); m21 = m.m21(); m22 = m.m22();
			}
		}
		if (hasOffset) {
			// Match Matrix4f.translate(offX, offY, offZ) bit-for-bit using nested org.joml.Math.fma
			// for every non-identity parent (including translation-only parents with signed zero or
			// non-finite offsets) so EQUAL-depth glint/overlay passes never z-fight.
			if (identity) {
				identity = false;
				translation = true;
				m30 = offX; m31 = offY; m32 = offZ;
			} else {
				m30 = fma(m00, offX, fma(m10, offY, fma(m20, offZ, m30)));
				m31 = fma(m01, offX, fma(m11, offY, fma(m21, offZ, m31)));
				m32 = fma(m02, offX, fma(m12, offY, fma(m22, offZ, m32)));
			}
		}

		int stride = layout.stride;
		int stride2 = stride * 2;
		int stride3 = stride * 3;
		int faceStride = stride * 4;
		int packedColor = FastVertexBuffer.packColor(color);
		int packedLight = FastVertexBuffer.packUv(light);
		int packedOverlay = FastVertexBuffer.packUv(overlay);
		boolean isEntity = layout == FastVertexLayout.ENTITY;
		boolean packedEntity = isEntity && FastVertexBuffer.LITTLE_ENDIAN;
		long overlayAndLight = packedEntity ? ((packedOverlay & 0xFFFFFFFFL) | ((long) packedLight << 32)) : 0L;
		long colorHi = packedEntity ? (((long) packedColor) << 32) : 0L;
		float[] px = sc.px, py = sc.py, pz = sc.pz;
		long[] pxy = sc.pxy, pzc = sc.pzc;

		CompiledCuboid c = singleCube;
		if (partBuf != null) {
			c = partBuf[0];
			partBuf[0] = null;
		}
		for (int ci = 0; ; ) {
			float cx0, cy0, cz0, exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ;
			if (identity) {
				cx0 = c.x0; cy0 = c.y0; cz0 = c.z0;
				exX = c.dx; exY = 0; exZ = 0;
				eyX = 0; eyY = c.dy; eyZ = 0;
				ezX = 0; ezY = 0; ezZ = c.dz;
			} else if (translation) {
				cx0 = c.x0 + m30; cy0 = c.y0 + m31; cz0 = c.z0 + m32;
				exX = c.dx; exY = 0; exZ = 0;
				eyX = 0; eyY = c.dy; eyZ = 0;
				ezX = 0; ezY = 0; ezZ = c.dz;
			} else {
				cx0 = fma(m00, c.x0, fma(m10, c.y0, fma(m20, c.z0, m30)));
				cy0 = fma(m01, c.x0, fma(m11, c.y0, fma(m21, c.z0, m31)));
				cz0 = fma(m02, c.x0, fma(m12, c.y0, fma(m22, c.z0, m32)));
				exX = m00 * c.dx; exY = m01 * c.dx; exZ = m02 * c.dx;
				eyX = m10 * c.dy; eyY = m11 * c.dy; eyZ = m12 * c.dy;
				ezX = m20 * c.dz; ezY = m21 * c.dz; ezZ = m22 * c.dz;
			}

			if (packedEntity) {
				long[] packedUvs = remapUv ? c.packedUvsRemapped(u0, du, v0, dv) : c.packedUvs;
				byte kind = c.canonicalKind;
				if (kind == CompiledCuboid.CANONICAL_UNMIRRORED_6) {
					emitCanonicalUnmirrored6Entity(address, packedUvs, cx0, cy0, cz0,
						exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ,
						colorHi, overlayAndLight,
						normals[CompiledCuboid.POS_X], normals[CompiledCuboid.NEG_X],
						normals[CompiledCuboid.POS_Y], normals[CompiledCuboid.NEG_Y],
						normals[CompiledCuboid.POS_Z], normals[CompiledCuboid.NEG_Z]);
					address += 24 * 36L;
				} else if (kind == CompiledCuboid.CANONICAL_MIRRORED_6) {
					emitCanonicalMirrored6Entity(address, packedUvs, cx0, cy0, cz0,
						exX, exY, exZ, eyX, eyY, eyZ, ezX, ezY, ezZ,
						colorHi, overlayAndLight,
						normals[CompiledCuboid.POS_X], normals[CompiledCuboid.NEG_X],
						normals[CompiledCuboid.POS_Y], normals[CompiledCuboid.NEG_Y],
						normals[CompiledCuboid.POS_Z], normals[CompiledCuboid.NEG_Z]);
					address += 24 * 36L;
				} else {
					float p1x = cx0 + exX, p1y = cy0 + exY, p1z = cz0 + exZ;
					float p2x = cx0 + eyX, p2y = cy0 + eyY, p2z = cz0 + eyZ;
					float p3x = p1x + eyX, p3y = p1y + eyY, p3z = p1z + eyZ;
					int faceCount = c.faceCount;
					int[] cornerPacks = c.cornerPacks;
					byte[] normalCodes = c.normalCodes;

					pxy[0] = (floatToRawIntBits(cx0) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(cy0)) << 32);
					pzc[0] = (floatToRawIntBits(cz0) & 0xFFFFFFFFL) | colorHi;
					pxy[1] = (floatToRawIntBits(p1x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p1y)) << 32);
					pzc[1] = (floatToRawIntBits(p1z) & 0xFFFFFFFFL) | colorHi;
					pxy[2] = (floatToRawIntBits(p2x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p2y)) << 32);
					pzc[2] = (floatToRawIntBits(p2z) & 0xFFFFFFFFL) | colorHi;
					pxy[3] = (floatToRawIntBits(p3x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p3y)) << 32);
					pzc[3] = (floatToRawIntBits(p3z) & 0xFFFFFFFFL) | colorHi;
					pxy[4] = (floatToRawIntBits(cx0 + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(cy0 + ezY)) << 32);
					pzc[4] = (floatToRawIntBits(cz0 + ezZ) & 0xFFFFFFFFL) | colorHi;
					pxy[5] = (floatToRawIntBits(p1x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p1y + ezY)) << 32);
					pzc[5] = (floatToRawIntBits(p1z + ezZ) & 0xFFFFFFFFL) | colorHi;
					pxy[6] = (floatToRawIntBits(p2x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p2y + ezY)) << 32);
					pzc[6] = (floatToRawIntBits(p2z + ezZ) & 0xFFFFFFFFL) | colorHi;
					pxy[7] = (floatToRawIntBits(p3x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p3y + ezY)) << 32);
					pzc[7] = (floatToRawIntBits(p3z + ezZ) & 0xFFFFFFFFL) | colorHi;

					for (int f = 0, puvOff = 0; f < faceCount; f++, puvOff += 4, address += faceStride) {
						// The axis-normal packers already produce exactly 24 bits.
						int normal = normals[normalCodes[f]];
						int pack = cornerPacks[f];

						int i0 = pack & 7;
						FastVertexBuffer.vertexEntityPacked(address, pxy[i0], pzc[i0], packedUvs[puvOff], overlayAndLight, normal);
						int i1 = (pack >>> 4) & 7;
						FastVertexBuffer.vertexEntityPacked(address + stride, pxy[i1], pzc[i1], packedUvs[puvOff + 1], overlayAndLight, normal);
						int i2 = (pack >>> 8) & 7;
						FastVertexBuffer.vertexEntityPacked(address + stride2, pxy[i2], pzc[i2], packedUvs[puvOff + 2], overlayAndLight, normal);
						int i3 = (pack >>> 12) & 7;
						FastVertexBuffer.vertexEntityPacked(address + stride3, pxy[i3], pzc[i3], packedUvs[puvOff + 3], overlayAndLight, normal);
					}
				}
			} else {
				float p1x = cx0 + exX, p1y = cy0 + exY, p1z = cz0 + exZ;
				float p2x = cx0 + eyX, p2y = cy0 + eyY, p2z = cz0 + eyZ;
				float p3x = p1x + eyX, p3y = p1y + eyY, p3z = p1z + eyZ;
				int faceCount = c.faceCount;
				int[] cornerPacks = c.cornerPacks;
				byte[] normalCodes = c.normalCodes;

				px[0] = cx0;        py[0] = cy0;        pz[0] = cz0;
				px[1] = p1x;        py[1] = p1y;        pz[1] = p1z;
				px[2] = p2x;        py[2] = p2y;        pz[2] = p2z;
				px[3] = p3x;        py[3] = p3y;        pz[3] = p3z;
				px[4] = cx0 + ezX;  py[4] = cy0 + ezY;  pz[4] = cz0 + ezZ;
				px[5] = p1x + ezX;  py[5] = p1y + ezY;  pz[5] = p1z + ezZ;
				px[6] = p2x + ezX;  py[6] = p2y + ezY;  pz[6] = p2z + ezZ;
				px[7] = p3x + ezX;  py[7] = p3y + ezY;  pz[7] = p3z + ezZ;
				float[] uvs = c.uvs;
				for (int f = 0, uvOff = 0; f < faceCount; f++, uvOff += 8) {
					int normal = normals[normalCodes[f]];
					int pack = cornerPacks[f];
					for (int corner = 0; corner < 4; corner++, address += stride) {
						int idx = (pack >>> (corner * 4)) & 7;
						FastVertexBuffer.position(address, px[idx], py[idx], pz[idx]);
						float u = uvs[uvOff + corner * 2];
						float v = uvs[uvOff + corner * 2 + 1];
						if (remapUv) {
							u = fma(u, du, u0);
							v = fma(v, dv, v0);
						}
						if (isEntity) {
							FastVertexBuffer.attributesEntity(address, packedColor, u, v, packedOverlay, packedLight, normal);
						} else {
							FastVertexBuffer.attributes(address, layout, packedColor, u, v, packedLight, packedOverlay, normal);
						}
					}
				}
			}
			if (++ci == cubeCount) {
				break;
			}
			c = partBuf[ci];
			partBuf[ci] = null;
		}
		FastVertexBuffer.finish(builder, address - stride, totalVertices);
		return true;
	}

	/**
	 * Straight-line register-only 24-vertex emission for canonical unmirrored 6-face
	 * {@link ModelPart.Cube}s ({@code DOWN, UP, WEST, NORTH, EAST, SOUTH}) into packed little-endian
	 * {@link FastVertexLayout#ENTITY} (stride 36) without any scratch array loads/stores.
	 */
	static void emitCanonicalUnmirrored6Entity(long address, long[] puv,
			float cx0, float cy0, float cz0,
			float exX, float exY, float exZ,
			float eyX, float eyY, float eyZ,
			float ezX, float ezY, float ezZ,
			long colorHi, long overlayAndLight,
			int nPosX, int nNegX, int nPosY, int nNegY, int nPosZ, int nNegZ) {
		float p1x = cx0 + exX, p1y = cy0 + exY, p1z = cz0 + exZ;
		float p2x = cx0 + eyX, p2y = cy0 + eyY, p2z = cz0 + eyZ;
		float p3x = p1x + eyX, p3y = p1y + eyY, p3z = p1z + eyZ;

		long xy0 = (floatToRawIntBits(cx0) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(cy0)) << 32);
		long zc0 = (floatToRawIntBits(cz0) & 0xFFFFFFFFL) | colorHi;
		long xy1 = (floatToRawIntBits(p1x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p1y)) << 32);
		long zc1 = (floatToRawIntBits(p1z) & 0xFFFFFFFFL) | colorHi;
		long xy2 = (floatToRawIntBits(p2x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p2y)) << 32);
		long zc2 = (floatToRawIntBits(p2z) & 0xFFFFFFFFL) | colorHi;
		long xy3 = (floatToRawIntBits(p3x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p3y)) << 32);
		long zc3 = (floatToRawIntBits(p3z) & 0xFFFFFFFFL) | colorHi;
		long xy4 = (floatToRawIntBits(cx0 + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(cy0 + ezY)) << 32);
		long zc4 = (floatToRawIntBits(cz0 + ezZ) & 0xFFFFFFFFL) | colorHi;
		long xy5 = (floatToRawIntBits(p1x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p1y + ezY)) << 32);
		long zc5 = (floatToRawIntBits(p1z + ezZ) & 0xFFFFFFFFL) | colorHi;
		long xy6 = (floatToRawIntBits(p2x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p2y + ezY)) << 32);
		long zc6 = (floatToRawIntBits(p2z + ezZ) & 0xFFFFFFFFL) | colorHi;
		long xy7 = (floatToRawIntBits(p3x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p3y + ezY)) << 32);
		long zc7 = (floatToRawIntBits(p3z + ezZ) & 0xFFFFFFFFL) | colorHi;

		// Face 0: DOWN (NEG_Y), corners 5, 4, 0, 1
		FastVertexBuffer.vertexEntityPacked(address,            xy5, zc5, puv[0],  overlayAndLight, nNegY);
		FastVertexBuffer.vertexEntityPacked(address + 36L,      xy4, zc4, puv[1],  overlayAndLight, nNegY);
		FastVertexBuffer.vertexEntityPacked(address + 72L,      xy0, zc0, puv[2],  overlayAndLight, nNegY);
		FastVertexBuffer.vertexEntityPacked(address + 108L,     xy1, zc1, puv[3],  overlayAndLight, nNegY);
		// Face 1: UP (POS_Y), corners 3, 2, 6, 7
		FastVertexBuffer.vertexEntityPacked(address + 144L,     xy3, zc3, puv[4],  overlayAndLight, nPosY);
		FastVertexBuffer.vertexEntityPacked(address + 180L,     xy2, zc2, puv[5],  overlayAndLight, nPosY);
		FastVertexBuffer.vertexEntityPacked(address + 216L,     xy6, zc6, puv[6],  overlayAndLight, nPosY);
		FastVertexBuffer.vertexEntityPacked(address + 252L,     xy7, zc7, puv[7],  overlayAndLight, nPosY);
		// Face 2: WEST (NEG_X), corners 0, 4, 6, 2
		FastVertexBuffer.vertexEntityPacked(address + 288L,     xy0, zc0, puv[8],  overlayAndLight, nNegX);
		FastVertexBuffer.vertexEntityPacked(address + 324L,     xy4, zc4, puv[9],  overlayAndLight, nNegX);
		FastVertexBuffer.vertexEntityPacked(address + 360L,     xy6, zc6, puv[10], overlayAndLight, nNegX);
		FastVertexBuffer.vertexEntityPacked(address + 396L,     xy2, zc2, puv[11], overlayAndLight, nNegX);
		// Face 3: NORTH (NEG_Z), corners 1, 0, 2, 3
		FastVertexBuffer.vertexEntityPacked(address + 432L,     xy1, zc1, puv[12], overlayAndLight, nNegZ);
		FastVertexBuffer.vertexEntityPacked(address + 468L,     xy0, zc0, puv[13], overlayAndLight, nNegZ);
		FastVertexBuffer.vertexEntityPacked(address + 504L,     xy2, zc2, puv[14], overlayAndLight, nNegZ);
		FastVertexBuffer.vertexEntityPacked(address + 540L,     xy3, zc3, puv[15], overlayAndLight, nNegZ);
		// Face 4: EAST (POS_X), corners 5, 1, 3, 7
		FastVertexBuffer.vertexEntityPacked(address + 576L,     xy5, zc5, puv[16], overlayAndLight, nPosX);
		FastVertexBuffer.vertexEntityPacked(address + 612L,     xy1, zc1, puv[17], overlayAndLight, nPosX);
		FastVertexBuffer.vertexEntityPacked(address + 648L,     xy3, zc3, puv[18], overlayAndLight, nPosX);
		FastVertexBuffer.vertexEntityPacked(address + 684L,     xy7, zc7, puv[19], overlayAndLight, nPosX);
		// Face 5: SOUTH (POS_Z), corners 4, 5, 7, 6
		FastVertexBuffer.vertexEntityPacked(address + 720L,     xy4, zc4, puv[20], overlayAndLight, nPosZ);
		FastVertexBuffer.vertexEntityPacked(address + 756L,     xy5, zc5, puv[21], overlayAndLight, nPosZ);
		FastVertexBuffer.vertexEntityPacked(address + 792L,     xy7, zc7, puv[22], overlayAndLight, nPosZ);
		FastVertexBuffer.vertexEntityPacked(address + 828L,     xy6, zc6, puv[23], overlayAndLight, nPosZ);
	}

	/**
	 * Straight-line register-only 24-vertex emission for canonical mirrored 6-face
	 * {@link ModelPart.Cube}s into packed little-endian {@link FastVertexLayout#ENTITY} (stride 36).
	 */
	static void emitCanonicalMirrored6Entity(long address, long[] puv,
			float cx0, float cy0, float cz0,
			float exX, float exY, float exZ,
			float eyX, float eyY, float eyZ,
			float ezX, float ezY, float ezZ,
			long colorHi, long overlayAndLight,
			int nPosX, int nNegX, int nPosY, int nNegY, int nPosZ, int nNegZ) {
		float p1x = cx0 + exX, p1y = cy0 + exY, p1z = cz0 + exZ;
		float p2x = cx0 + eyX, p2y = cy0 + eyY, p2z = cz0 + eyZ;
		float p3x = p1x + eyX, p3y = p1y + eyY, p3z = p1z + eyZ;

		long xy0 = (floatToRawIntBits(cx0) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(cy0)) << 32);
		long zc0 = (floatToRawIntBits(cz0) & 0xFFFFFFFFL) | colorHi;
		long xy1 = (floatToRawIntBits(p1x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p1y)) << 32);
		long zc1 = (floatToRawIntBits(p1z) & 0xFFFFFFFFL) | colorHi;
		long xy2 = (floatToRawIntBits(p2x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p2y)) << 32);
		long zc2 = (floatToRawIntBits(p2z) & 0xFFFFFFFFL) | colorHi;
		long xy3 = (floatToRawIntBits(p3x) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p3y)) << 32);
		long zc3 = (floatToRawIntBits(p3z) & 0xFFFFFFFFL) | colorHi;
		long xy4 = (floatToRawIntBits(cx0 + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(cy0 + ezY)) << 32);
		long zc4 = (floatToRawIntBits(cz0 + ezZ) & 0xFFFFFFFFL) | colorHi;
		long xy5 = (floatToRawIntBits(p1x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p1y + ezY)) << 32);
		long zc5 = (floatToRawIntBits(p1z + ezZ) & 0xFFFFFFFFL) | colorHi;
		long xy6 = (floatToRawIntBits(p2x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p2y + ezY)) << 32);
		long zc6 = (floatToRawIntBits(p2z + ezZ) & 0xFFFFFFFFL) | colorHi;
		long xy7 = (floatToRawIntBits(p3x + ezX) & 0xFFFFFFFFL) | (((long) floatToRawIntBits(p3y + ezY)) << 32);
		long zc7 = (floatToRawIntBits(p3z + ezZ) & 0xFFFFFFFFL) | colorHi;

		// Face 0: DOWN (NEG_Y), corners 0, 1, 5, 4
		FastVertexBuffer.vertexEntityPacked(address,            xy0, zc0, puv[0],  overlayAndLight, nNegY);
		FastVertexBuffer.vertexEntityPacked(address + 36L,      xy1, zc1, puv[1],  overlayAndLight, nNegY);
		FastVertexBuffer.vertexEntityPacked(address + 72L,      xy5, zc5, puv[2],  overlayAndLight, nNegY);
		FastVertexBuffer.vertexEntityPacked(address + 108L,     xy4, zc4, puv[3],  overlayAndLight, nNegY);
		// Face 1: UP (POS_Y), corners 6, 7, 3, 2
		FastVertexBuffer.vertexEntityPacked(address + 144L,     xy6, zc6, puv[4],  overlayAndLight, nPosY);
		FastVertexBuffer.vertexEntityPacked(address + 180L,     xy7, zc7, puv[5],  overlayAndLight, nPosY);
		FastVertexBuffer.vertexEntityPacked(address + 216L,     xy3, zc3, puv[6],  overlayAndLight, nPosY);
		FastVertexBuffer.vertexEntityPacked(address + 252L,     xy2, zc2, puv[7],  overlayAndLight, nPosY);
		// Face 2: WEST mirrored -> EAST (POS_X), corners 3, 7, 5, 1
		FastVertexBuffer.vertexEntityPacked(address + 288L,     xy3, zc3, puv[8],  overlayAndLight, nPosX);
		FastVertexBuffer.vertexEntityPacked(address + 324L,     xy7, zc7, puv[9],  overlayAndLight, nPosX);
		FastVertexBuffer.vertexEntityPacked(address + 360L,     xy5, zc5, puv[10], overlayAndLight, nPosX);
		FastVertexBuffer.vertexEntityPacked(address + 396L,     xy1, zc1, puv[11], overlayAndLight, nPosX);
		// Face 3: NORTH (NEG_Z), corners 2, 3, 1, 0
		FastVertexBuffer.vertexEntityPacked(address + 432L,     xy2, zc2, puv[12], overlayAndLight, nNegZ);
		FastVertexBuffer.vertexEntityPacked(address + 468L,     xy3, zc3, puv[13], overlayAndLight, nNegZ);
		FastVertexBuffer.vertexEntityPacked(address + 504L,     xy1, zc1, puv[14], overlayAndLight, nNegZ);
		FastVertexBuffer.vertexEntityPacked(address + 540L,     xy0, zc0, puv[15], overlayAndLight, nNegZ);
		// Face 4: EAST mirrored -> WEST (NEG_X), corners 6, 2, 0, 4
		FastVertexBuffer.vertexEntityPacked(address + 576L,     xy6, zc6, puv[16], overlayAndLight, nNegX);
		FastVertexBuffer.vertexEntityPacked(address + 612L,     xy2, zc2, puv[17], overlayAndLight, nNegX);
		FastVertexBuffer.vertexEntityPacked(address + 648L,     xy0, zc0, puv[18], overlayAndLight, nNegX);
		FastVertexBuffer.vertexEntityPacked(address + 684L,     xy4, zc4, puv[19], overlayAndLight, nNegX);
		// Face 5: SOUTH (POS_Z), corners 7, 6, 4, 5
		FastVertexBuffer.vertexEntityPacked(address + 720L,     xy7, zc7, puv[20], overlayAndLight, nPosZ);
		FastVertexBuffer.vertexEntityPacked(address + 756L,     xy6, zc6, puv[21], overlayAndLight, nPosZ);
		FastVertexBuffer.vertexEntityPacked(address + 792L,     xy4, zc4, puv[22], overlayAndLight, nPosZ);
		FastVertexBuffer.vertexEntityPacked(address + 828L,     xy5, zc5, puv[23], overlayAndLight, nPosZ);
	}

	private static void clearPartBuf(CompiledCuboid[] buf, int count) {
		for (int i = 0; i < count; i++) {
			buf[i] = null;
		}
	}

	private static int packAxisNormal(float nx, float ny, float nz, boolean trusted) {
		if (!trusted) {
			float inv = invsqrt(fma(nx, nx, fma(ny, ny, nz * nz)));
			nx *= inv; ny *= inv; nz *= inv;
		}
		return VertexPacking.normal(nx, ny, nz);
	}

	public static boolean write(VertexConsumer consumer, PoseStack.Pose pose, ModelPart.Polygon[] polygons,
			int light, int overlay, int color) {
		return write(consumer, pose, polygons, light, overlay, color, false);
	}

	public static boolean write(VertexConsumer consumer, PoseStack.Pose pose, ModelPart.Polygon[] polygons,
			int light, int overlay, int color, boolean mirrored) {
		float u0 = 0.0f, du = 1.0f, v0 = 0.0f, dv = 1.0f;
		boolean remapUv = false;
		if (consumer instanceof SpriteExpander expander) {
			TextureAtlasSprite sprite = expander.ephemera$sprite();
			if (sprite == null) {
				return false;
			}
			consumer = expander.ephemera$delegate();
			u0 = sprite.getU0();
			du = sprite.getU1() - u0;
			v0 = sprite.getV0();
			dv = sprite.getV1() - v0;
			remapUv = true;
		}
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		int faceCount = polygons.length;
		if (layout == null || !layout.model || faceCount == 0 || faceCount > 6) {
			return false;
		}
		boolean trustedNormals = false;
		Matrix3f normalMatrix = null;
		if (layout.normal >= 0) {
			if (!((Object) pose instanceof PoseAccess access)) {
				return false;
			}
			trustedNormals = access.ephemera$trustedNormals();
			normalMatrix = pose.normal();
		}
		for (ModelPart.Polygon polygon : polygons) {
			if (polygon == null || polygon.normal() == null) {
				return false;
			}
			ModelPart.Vertex[] vertices = polygon.vertices();
			if (vertices == null || vertices.length != 4
					|| vertices[0] == null || vertices[1] == null || vertices[2] == null || vertices[3] == null) {
				return false;
			}
		}
		Matrix4f matrix = pose.pose();
		int properties = matrix.properties();
		boolean identity = (properties & org.joml.Matrix4fc.PROPERTY_IDENTITY) != 0;
		boolean translation = !identity && (properties & org.joml.Matrix4fc.PROPERTY_TRANSLATION) != 0;
		float m00 = 0, m01 = 0, m02 = 0, m10 = 0, m11 = 0, m12 = 0, m20 = 0, m21 = 0, m22 = 0;
		float m30 = 0, m31 = 0, m32 = 0;
		if (!identity) {
			m30 = matrix.m30(); m31 = matrix.m31(); m32 = matrix.m32();
			if (!translation) {
				m00 = matrix.m00(); m01 = matrix.m01(); m02 = matrix.m02();
				m10 = matrix.m10(); m11 = matrix.m11(); m12 = matrix.m12();
				m20 = matrix.m20(); m21 = matrix.m21(); m22 = matrix.m22();
			}
		}
		int vertexCount = faceCount * 4;
		long start = FastVertexBuffer.reserve(builder, layout, vertexCount);
		if (start == 0) {
			return false;
		}
		int stride = layout.stride;
		boolean isEntity = layout == FastVertexLayout.ENTITY;
		int packedColor = FastVertexBuffer.packColor(color);
		int packedLight = FastVertexBuffer.packUv(light);
		int packedOverlay = FastVertexBuffer.packUv(overlay);
		long address = start;
		int n0 = 0, n2 = 0, n3 = 0;
		for (int face = 0; face < faceCount; face++) {
			ModelPart.Polygon polygon = polygons[face];
			int normal = 0;
			if (normalMatrix != null) {
				Vector3fc pn = polygon.normal();
				if (face == 1 && isOpposite(pn, polygons[0].normal())) {
					normal = FastVertexTransforms.negatePackedNormal(n0);
				} else if (face == 4 && isOpposite(pn, polygons[2].normal())) {
					normal = FastVertexTransforms.negatePackedNormal(n2);
				} else if (face == 5 && isOpposite(pn, polygons[3].normal())) {
					normal = FastVertexTransforms.negatePackedNormal(n3);
				} else {
					normal = FastVertexTransforms.normal(normalMatrix, trustedNormals, pn.x(), pn.y(), pn.z());
					if (face == 0) n0 = normal;
					else if (face == 2) n2 = normal;
					else if (face == 3) n3 = normal;
				}
			}
			ModelPart.Vertex[] vertices = polygon.vertices();
			for (int corner = 0; corner < 4; corner++, address += stride) {
				ModelPart.Vertex vertex = vertices[corner];
				if (faceCount != 6 || face < 2
						|| !copyCorner(start, address, stride, polygons, vertex, face, corner, mirrored)) {
					float vx = vertex.worldX(), vy = vertex.worldY(), vz = vertex.worldZ();
					if (identity) {
						FastVertexBuffer.position(address, vx, vy, vz);
					} else if (translation) {
						FastVertexBuffer.position(address, vx + m30, vy + m31, vz + m32);
					} else {
						FastVertexBuffer.position(address,
							fma(m00, vx, fma(m10, vy, fma(m20, vz, m30))),
							fma(m01, vx, fma(m11, vy, fma(m21, vz, m31))),
							fma(m02, vx, fma(m12, vy, fma(m22, vz, m32))));
					}
				}
				float u = remapUv ? fma(vertex.u(), du, u0) : vertex.u();
				float v = remapUv ? fma(vertex.v(), dv, v0) : vertex.v();
				if (isEntity) {
					FastVertexBuffer.attributesEntity(address, packedColor, u, v, packedOverlay, packedLight, normal);
				} else {
					FastVertexBuffer.attributes(address, layout, packedColor, u, v, packedLight, packedOverlay, normal);
				}
			}
		}
		FastVertexBuffer.finish(builder, address - stride, vertexCount);
		return true;
	}

	private static boolean isOpposite(Vector3fc a, Vector3fc b) {
		return a.x() == -b.x() && a.y() == -b.y() && a.z() == -b.z();
	}

	private static boolean copyCorner(long start, long address, int stride, ModelPart.Polygon[] polygons,
			ModelPart.Vertex vertex, int face, int corner, boolean mirrored) {
		int reversal = mirrored ? 3 : 0;
		int source = (SIDE_CORNERS[face - 2] >>> ((corner ^ reversal) * 4) & 7) ^ reversal;
		ModelPart.Vertex original = polygons[source >>> 2].vertices()[source & 3];
		// Polygon arrays are mutable. Reuse only when the current inputs match bit for bit.
		if (floatToRawIntBits(original.worldX()) != floatToRawIntBits(vertex.worldX())
				|| floatToRawIntBits(original.worldY()) != floatToRawIntBits(vertex.worldY())
				|| floatToRawIntBits(original.worldZ()) != floatToRawIntBits(vertex.worldZ())) {
			return false;
		}
		long sourceAddress = start + source * stride;
		memPutInt(address, memGetInt(sourceAddress));
		memPutInt(address + 4, memGetInt(sourceAddress + 4));
		memPutInt(address + 8, memGetInt(sourceAddress + 8));
		return true;
	}
}
