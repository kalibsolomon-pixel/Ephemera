package com.ephemera.engine.worldgen;

import net.minecraft.SharedConstants;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChunkDensityMapperTest {
	@BeforeAll
	static void setup() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	@Test
	void fieldsMatchVanillaInEveryDimension() throws ReflectiveOperationException {
		var lookup = VanillaRegistries.createLookup();
		for (var settings : java.util.List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.NETHER,
				NoiseGeneratorSettings.END)) {
			var router = RandomState.create(lookup, settings, 7843L).router();
			int visitsSaved = compareWithVanilla(router);
			assertTrue(visitsSaved >= 0, settings::toString);
			if (settings == NoiseGeneratorSettings.OVERWORLD) assertTrue(visitsSaved > 0);
		}
	}

	private static int compareWithVanilla(NoiseRouter router) throws ReflectiveOperationException {
		int[] visits = new int[2];
		NoiseRouter expected = router.mapAll(node -> { visits[0]++; return node; });
		NoiseRouter actual = new ChunkDensityMapper(node -> { visits[1]++; return node; }).map(router);
		for (var field : NoiseRouter.class.getRecordComponents()) {
			var vanilla = (DensityFunction) field.getAccessor().invoke(expected);
			var mapped = (DensityFunction) field.getAccessor().invoke(actual);
			for (int i = -4; i <= 4; i++) {
				var point = new DensityFunction.SinglePointContext(i * 239, 64 + i * 32, i * -701);
				assertEquals(vanilla.compute(point), mapped.compute(point), field.getName());
			}
		}
		return visits[0] - visits[1];
	}

	@Test
	void sharedNodesAreMappedOncePerChunkAndNeverSharedAcrossChunks() {
		var base = DensityFunctions.yClampedGradient(0, 100, -2, 2);
		var graph = DensityFunctions.add(base, base);
		for (int i = 1; i <= 2; i++) {
			int[] visits = {0};
			var replacement = DensityFunctions.constant(i);
			var mapper = new ChunkDensityMapper(node -> {
				if (node != base) return node;
				visits[0]++;
				return replacement;
			});
			assertEquals(2.0 * i, mapper.apply(graph).compute(new DensityFunction.SinglePointContext(0, 0, 0)));
			assertEquals(1, visits[0]);
		}
	}

	@Test
	void customNodesAndTheirParentsAreRevisited() {
		int[] visits = {0};
		DensityFunction custom = new DensityFunction.SimpleFunction() {
			@Override public double compute(FunctionContext c) { return 0; }
			@Override public double minValue() { return -1; }
			@Override public double maxValue() { return 1; }
			@Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { throw new AssertionError(); }
			@Override public DensityFunction mapChildren(Visitor visitor) { visits[0]++; return this; }
		};
		var parent = custom.abs();
		new ChunkDensityMapper(node -> node).apply(DensityFunctions.add(parent, parent));
		assertEquals(2, visits[0]);
	}
}
