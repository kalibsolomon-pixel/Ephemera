package com.ephemera.mixin.common.worldgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 7B {@link StateTestingPredicateFastMixin} offset-replacement contract: the
 * scratch rewrite of {@code BlockPos.offset(Vec3i)} inside
 * {@code StateTestingPredicate.test} must be bit-exact with vanilla over the practical worldgen
 * grid, the zero-offset path must hand back the caller's own position untouched, and the
 * in-block-query re-entrancy guard must fall back to fresh allocations so a nested predicate can
 * never alias a scratch still being read by an outer {@code getBlockState}.
 */
final class Wave7BStateTestingPredicateOffsetTest {
	private static final Vec3i[] OFFSETS = {
		Vec3i.ZERO, new Vec3i(0, 0, 0),
		new Vec3i(1, 0, 0), new Vec3i(-1, 0, 0), new Vec3i(0, 1, 0), new Vec3i(0, 0, -1),
		new Vec3i(3, -1, 2), new Vec3i(-16, 16, -16), new Vec3i(16, 16, 16), new Vec3i(-9, 7, -4)
	};
	private static final BlockPos[] POSITIONS = {
		BlockPos.ZERO, new BlockPos(3, -1, 2), new BlockPos(-128, -64, -32),
		new BlockPos(1024, -2032, 4096), new BlockPos(-9_876_543, 2047, 9_876_543)
	};
	private static final Field CONFIG_FIELD;
	private static final Field IN_BLOCK_QUERY_FIELD;
	private static final StateTestingPredicateFastMixin MIXIN = new StateTestingPredicateFastMixin() {};

	static {
		try {
			CONFIG_FIELD = EphemeraCommon.class.getDeclaredField("config");
			CONFIG_FIELD.setAccessible(true);
			IN_BLOCK_QUERY_FIELD = StateTestingPredicateFastMixin.class.getDeclaredField("EPHEMERA$IN_BLOCK_QUERY");
			IN_BLOCK_QUERY_FIELD.setAccessible(true);
		} catch (ReflectiveOperationException reflectionFailure) {
			throw new ExceptionInInitializerError(reflectionFailure);
		}
	}

	@BeforeAll
	static void seedConfig() throws ReflectiveOperationException {
		CONFIG_FIELD.set(null, new EphemeraConfig());
		((boolean[]) ((ThreadLocal<?>) IN_BLOCK_QUERY_FIELD.get(null)).get())[0] = false;
	}

	@AfterAll
	static void clearConfig() throws ReflectiveOperationException {
		CONFIG_FIELD.set(null, null);
		((boolean[]) ((ThreadLocal<?>) IN_BLOCK_QUERY_FIELD.get(null)).get())[0] = false;
	}

	private boolean inBlockQuery() throws ReflectiveOperationException {
		return ((boolean[]) ((ThreadLocal<?>) IN_BLOCK_QUERY_FIELD.get(null)).get())[0];
	}

	private void setInBlockQuery(boolean inQuery) throws ReflectiveOperationException {
		((boolean[]) ((ThreadLocal<?>) IN_BLOCK_QUERY_FIELD.get(null)).get())[0] = inQuery;
	}

	private BlockPos offset(BlockPos pos, Vec3i offsetVec) {
		return MIXIN.ephemera$offsetWithoutAllocating(pos, offsetVec);
	}

	@Test
	void zeroOffsetReturnsTheCallerPositionUntouched() throws ReflectiveOperationException {
		for (BlockPos pos : POSITIONS) {
			for (Vec3i offsetVec : List.of(Vec3i.ZERO, new Vec3i(0, 0, 0))) {
				setInBlockQuery(false);
				assertSame(pos, offset(pos, offsetVec), "zero offset must be the identity");
				setInBlockQuery(true);
				assertSame(pos, offset(pos, offsetVec), "zero offset stays the identity inside block queries");
			}
		}
		setInBlockQuery(false);
	}

	@Test
	void scratchOffsetsMatchVanillaBitExactlyOverTheWorldgenGrid() throws ReflectiveOperationException {
		setInBlockQuery(false);
		for (BlockPos pos : POSITIONS) {
			for (Vec3i offsetVec : OFFSETS) {
				BlockPos fast = offset(pos, offsetVec);
				BlockPos vanilla = pos.offset(offsetVec);
				assertEquals(vanilla.getX(), fast.getX(), "x must match BlockPos.offset");
				assertEquals(vanilla.getY(), fast.getY(), "y must match BlockPos.offset");
				assertEquals(vanilla.getZ(), fast.getZ(), "z must match BlockPos.offset");
				assertEquals(vanilla, fast, "scratch offset must equal vanilla offset");
				assertEquals(vanilla.asLong(), fast.asLong(), "packed long must match too");
			}
		}
	}

	@Test
	void consecutiveGrantsReuseOneScratchSlotWithFreshContent() throws ReflectiveOperationException {
		setInBlockQuery(false);
		BlockPos pos = new BlockPos(7, -8, 9);
		Vec3i offsetVec = new Vec3i(2, 1, -3);
		BlockPos first = offset(pos, offsetVec);
		assertEquals(pos.offset(offsetVec), first, "first grant must match vanilla arithmetic");
		BlockPos second = offset(new BlockPos(100, 200, -300), offsetVec);
		assertSame(first, second, "sequential grants must reuse the per-thread scratch");
		assertEquals(new BlockPos(102, 201, -303), second, "reused scratch must carry fresh content");
		// first aliases second: the slot was rewritten by design, never duplicated.
		assertNotSame(pos.offset(offsetVec), first, "vanilla allocations must stay independent of the scratch");
	}

	@Test
	void reentrantGrantInsideBlockQueryFallsBackToVanillaAndLeavesOuterScratchIntact() throws ReflectiveOperationException {
		setInBlockQuery(false);
		BlockPos outerPos = new BlockPos(-50, 60, -70);
		Vec3i offsetVec = new Vec3i(4, -2, 5);
		BlockPos outerScratch = offset(outerPos, offsetVec);
		Vec3i outerContent = new Vec3i(outerScratch.getX(), outerScratch.getY(), outerScratch.getZ());

		// Simulate the release hook's mark around an in-flight getBlockState(outerScratch).
		setInBlockQuery(true);
		BlockPos innerPos = new BlockPos(11, -12, 13);
		Vec3i innerOffset = new Vec3i(-5, 3, 1);
		BlockPos inner = offset(innerPos, innerOffset);
		assertNotSame(inner, outerScratch, "re-entrant grant must not hand out the in-flight scratch");
		assertEquals(innerPos.offset(innerOffset), inner, "fallback must still be bit-exact with vanilla");

		// The inner fallback must not have disturbed the scratch the outer query is reading.
		assertEquals(outerContent.getX(), outerScratch.getX(), "outer scratch x must stay untouched");
		assertEquals(outerContent.getY(), outerScratch.getY(), "outer scratch y must stay untouched");
		assertEquals(outerContent.getZ(), outerScratch.getZ(), "outer scratch z must stay untouched");

		setInBlockQuery(false);
		BlockPos resumed = offset(new BlockPos(1, 2, 3), offsetVec);
		assertSame(resumed, outerScratch, "after the query returns the scratch becomes grantable again");
	}

	@Test
	void disabledConfigFallsBackToFreshVanillaAllocations() throws ReflectiveOperationException {
		Object enabledConfig = CONFIG_FIELD.get(null);
		try {
			EphemeraConfig disabled = new EphemeraConfig();
			disabled.engineFastWorldgenNoise = false;
			CONFIG_FIELD.set(null, disabled);
			setInBlockQuery(false);
			BlockPos pos = new BlockPos(-3, 4, -5);
			Vec3i offsetVec = new Vec3i(6, -7, 8);
			BlockPos first = offset(pos, offsetVec);
			BlockPos second = offset(pos, offsetVec);
			assertEquals(pos.offset(offsetVec), first, "disabled path must match vanilla arithmetic");
			assertNotSame(first, second, "disabled path must allocate fresh positions");
			assertFalse(inBlockQuery(), "disabled grants must not touch the re-entrancy guard");
		} finally {
			CONFIG_FIELD.set(null, enabledConfig);
			setInBlockQuery(false);
		}
	}

	@Test
	void vanillaTestBridgeShapeStillMatchesTheMixinTargets() throws ReflectiveOperationException {
		// initialize=false: codec-backed <clinit> would need full game bootstrap; method reflection
		// needs only the raw class.
		Class<?> predicateClass = Class.forName(
			"net.minecraft.world.level.levelgen.blockpredicates.StateTestingPredicate",
			false, Wave7BStateTestingPredicateOffsetTest.class.getClassLoader());
		// 26.2 declares test(WorldGenLevel, BlockPos); 26.3 widened the parameter to LevelAccessor.
		Method bridge = null;
		for (Method method : predicateClass.getDeclaredMethods()) {
			Class<?>[] parameters = method.getParameterTypes();
			if (method.getName().equals("test") && parameters.length == 2
					&& parameters[1] == BlockPos.class && method.getReturnType() == boolean.class) {
				bridge = method;
				break;
			}
		}
		assertTrue(bridge != null, "the two-argument test bridge must exist");
		assertTrue(Modifier.isFinal(bridge.getModifiers()), "the test bridge must stay final");
		assertTrue(Modifier.isPublic(bridge.getModifiers()), "the test bridge must stay public");
		String levelInterface = bridge.getParameterTypes()[0].getName();
		assertTrue(levelInterface.equals("net.minecraft.world.level.WorldGenLevel")
				|| levelInterface.equals("net.minecraft.world.level.LevelAccessor"),
			"unexpected level parameter type: " + levelInterface);

		Method stateHook = null;
		for (Method method : predicateClass.getDeclaredMethods()) {
			Class<?>[] parameters = method.getParameterTypes();
			if (method.getName().equals("test") && parameters.length == 1
					&& parameters[0] == net.minecraft.world.level.block.state.BlockState.class) {
				stateHook = method;
				break;
			}
		}
		assertTrue(stateHook != null, "the abstract test(BlockState) hook must exist");
		assertTrue(Modifier.isAbstract(stateHook.getModifiers()), "test(BlockState) must stay abstract");
	}

	@Test
	void knownStateTestingPredicateSubclassesOnlyOverrideTheStateHook() throws ReflectiveOperationException {
		// initialize=false: concrete predicates build codecs in <clinit>, which needs full game
		// bootstrap; method reflection needs only the raw classes.
		ClassLoader loader = Wave7BStateTestingPredicateOffsetTest.class.getClassLoader();
		Class<?> predicateClass = Class.forName(
			"net.minecraft.world.level.levelgen.blockpredicates.StateTestingPredicate", false, loader);
		for (String name : new String[] {
			"net.minecraft.world.level.levelgen.blockpredicates.MatchingBlocksPredicate",
			"net.minecraft.world.level.levelgen.blockpredicates.MatchingFluidsPredicate",
			"net.minecraft.world.level.levelgen.blockpredicates.MatchingBlockTagPredicate",
			"net.minecraft.world.level.levelgen.blockpredicates.SolidPredicate",
			"net.minecraft.world.level.levelgen.blockpredicates.ReplaceablePredicate"
		}) {
			Class<?> subclass;
			try {
				subclass = Class.forName(name, false, loader);
			} catch (ClassNotFoundException versionDifference) {
				continue; // version-specific predicate sets differ; assert whatever this version ships
			}
			assertTrue(predicateClass.isAssignableFrom(subclass), name + " must extend StateTestingPredicate");
			for (Method method : subclass.getDeclaredMethods()) {
				if (method.getName().equals("test")) {
					assertEquals(1, method.getParameterCount(),
						name + " must only override the one-argument test(BlockState) hook");
				}
			}
		}
	}
}
