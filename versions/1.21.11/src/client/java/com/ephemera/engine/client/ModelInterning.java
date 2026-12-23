package com.ephemera.engine.client;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.memory.CanonicalInterner;
import com.ephemera.core.memory.MemoryPressurePolicy;
import net.minecraft.client.renderer.block.model.BakedQuad;
import org.joml.Vector3fc;

/** In 1.21.11 the sprite, tint and lighting fields belong to the quad itself. */
public final class ModelInterning {
	private static final CanonicalInterner<Vector3fc> POSITIONS =
		new CanonicalInterner<>(1024, 32768, Vector3fc::hashCode, Vector3fc::equals);
	private static final CanonicalInterner<BakedQuad> QUADS =
		new CanonicalInterner<>(2048, 65536, BakedQuad::hashCode, BakedQuad::equals);

	private ModelInterning() {}

	public static BakedQuad internQuad(BakedQuad quad) {
		if (quad == null || !EphemeraCommon.config().memoryDeduplicateModels) return quad;
		Vector3fc a = POSITIONS.intern(quad.position0());
		Vector3fc b = POSITIONS.intern(quad.position1());
		Vector3fc c = POSITIONS.intern(quad.position2());
		Vector3fc d = POSITIONS.intern(quad.position3());
		if (a != quad.position0() || b != quad.position1() || c != quad.position2() || d != quad.position3()) {
			quad = new BakedQuad(a, b, c, d, quad.packedUV0(), quad.packedUV1(), quad.packedUV2(), quad.packedUV3(),
				quad.tintIndex(), quad.direction(), quad.sprite(), quad.shade(), quad.lightEmission());
		}
		BakedQuad canonical = QUADS.intern(quad);
		if (canonical != quad) MemoryPressurePolicy.recordDedupSaved(1L, 80L);
		return canonical;
	}

	public static void onReloadComplete() {
		POSITIONS.clear();
		QUADS.clear();
	}
}
