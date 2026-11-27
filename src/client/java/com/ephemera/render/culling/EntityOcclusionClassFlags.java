package com.ephemera.render.culling;

/**
 * Per-instance atomic tri-state byte caches ({@code 0 = unknown, 1 = true, 2 = false}) stored
 * directly on {@code EntityRenderer} instances so crowded multi-species scenes avoid repeated
 * {@code ClassValue} hash lookups without static-slot thrashing.
 */
public interface EntityOcclusionClassFlags {
	byte UNKNOWN = 0;
	byte TRUE = 1;
	byte FALSE = 2;

	byte ephemera$vanillaFlag();
	void ephemera$setVanillaFlag(byte flag);

	byte ephemera$stdShadowFlag();
	void ephemera$setStdShadowFlag(byte flag);
}
