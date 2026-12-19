package com.ephemera.engine.worldgen;

import java.util.IdentityHashMap;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseRouter;

/**
 * NoiseChunk.wrap already canonicalizes the result of each visit. Remember the original
 * nodes too, so a shared subgraph doesn't have to be rebuilt before every cache lookup.
 * This is specific to a single NoiseChunk traversal with its idempotent wrapping visitor.
 */
public final class ChunkDensityMapper implements DensityFunction.Visitor {
	private static final ClassValue<Boolean> VANILLA = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			return type.getNestHost() == DensityFunctions.class;
		}
	};

	private final DensityFunction.Visitor wrap;
	private final IdentityHashMap<DensityFunction, DensityFunction> mapped = new IdentityHashMap<>(256);
	private int foreignVisits;

	public ChunkDensityMapper(DensityFunction.Visitor wrap) {
		this.wrap = wrap;
	}

	@Override
	public DensityFunction apply(DensityFunction node) {
		DensityFunction known = mapped.get(node);
		if (known != null) return known;
		int before = foreignVisits;
		// Third-party functions can observe each visit. Never memoize them or their parents.
		if (!VANILLA.get(node.getClass())) foreignVisits++;
		DensityFunction result = wrap.apply(node.mapChildren(this));
		if (before == foreignVisits) mapped.put(node, result);
		return result;
	}

	@Override
	public DensityFunction.NoiseHolder visitNoise(DensityFunction.NoiseHolder noise) {
		return wrap.visitNoise(noise);
	}

	private DensityFunction root(DensityFunction node) {
		return VANILLA.get(node.getClass()) ? apply(node) : node.mapAll(wrap);
	}

	/** Match NoiseRouter.mapAll's field order so first visits register interpolators in vanilla order. */
	public NoiseRouter map(NoiseRouter r) {
		return new NoiseRouter(root(r.barrierNoise()), root(r.fluidLevelFloodednessNoise()),
			root(r.fluidLevelSpreadNoise()), root(r.lavaNoise()), root(r.temperature()), root(r.vegetation()),
			root(r.continents()), root(r.erosion()), root(r.depth()), root(r.ridges()),
			root(r.preliminarySurfaceLevel()), root(r.finalDensity()), root(r.veinToggle()),
			root(r.veinRidged()), root(r.veinGap()));
	}
}
