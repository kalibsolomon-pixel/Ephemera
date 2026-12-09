package com.ephemera.engine.worldgen;

/**
 * Primitive seed access and a zero-allocation float draw for material rules.
 */
public interface XoroshiroPositionalFastAccess {
	float ephemera$nextFloatAt(int x, int y, int z);
	long ephemera$seedLo();
	long ephemera$seedHi();
}
