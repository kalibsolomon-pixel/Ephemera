package com.ephemera.mixin.common.worldgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 7B {@link MonsterRoomFeatureFastMixin} dungeon-scan offset contract: the
 * two-slot ring must reproduce {@code BlockPos.offset(III)} bit-exactly over the dungeon room
 * scan grid, rotate so consecutive attempts never share a live slot, and keep coordinate
 * snapshots taken by {@code setBlock}-style sinks (which read coordinates into locals, like
 * {@code LevelChunk.setBlockState} does) immune to later grants that reuse the slot.
 */
final class Wave7BMonsterRoomFeatureOffsetTest {
	/** {@code MonsterRoomFeature.place} scans x/z in [-yRadius-1, yRadius+1], y in [-2, 4]. */
	private static final int[] SCAN_DELTAS = {-5, -4, -3, -2, -1, 0, 1, 2, 3, 4, 5};
	private static final BlockPos[] ORIGINS = {
		new BlockPos(48, -54, 96), new BlockPos(-1024, 60, 2048), BlockPos.ZERO, new BlockPos(-7, -13, 11)
	};
	private static final Field CONFIG_FIELD;
	private static final MonsterRoomFeatureFastMixin MIXIN = new MonsterRoomFeatureFastMixin() {};

	static {
		try {
			CONFIG_FIELD = EphemeraCommon.class.getDeclaredField("config");
			CONFIG_FIELD.setAccessible(true);
		} catch (ReflectiveOperationException reflectionFailure) {
			throw new ExceptionInInitializerError(reflectionFailure);
		}
	}

	@BeforeAll
	static void seedConfig() throws ReflectiveOperationException {
		CONFIG_FIELD.set(null, new EphemeraConfig());
	}

	@AfterAll
	static void clearConfig() throws ReflectiveOperationException {
		CONFIG_FIELD.set(null, null);
	}

	private BlockPos offset(BlockPos origin, int x, int y, int z) {
		return MIXIN.ephemera$offsetWithoutAllocating(origin, x, y, z);
	}

	@Test
	void ringOffsetsMatchVanillaBitExactlyOverTheDungeonScanGrid() {
		for (BlockPos origin : ORIGINS) {
			for (int dx : SCAN_DELTAS) {
				for (int dy : new int[] {-2, -1, 0, 1, 2, 3, 4}) {
					for (int dz : SCAN_DELTAS) {
						BlockPos fast = offset(origin, dx, dy, dz);
						BlockPos vanilla = origin.offset(dx, dy, dz);
						assertEquals(vanilla.getX(), fast.getX(), "x must match BlockPos.offset(III)");
						assertEquals(vanilla.getY(), fast.getY(), "y must match BlockPos.offset(III)");
						assertEquals(vanilla.getZ(), fast.getZ(), "z must match BlockPos.offset(III)");
						assertEquals(vanilla.asLong(), fast.asLong(), "packed long must match");
					}
				}
			}
		}
	}

	@Test
	void ringRotatesAcrossTwoSlotsSoConsecutiveGrantsDiffer() {
		BlockPos origin = new BlockPos(64, -64, 64);
		BlockPos first = offset(origin, 1, 0, 1);
		BlockPos second = offset(origin, -1, 1, -1);
		assertNotSame(first, second, "consecutive grants must use different ring slots");
		assertEquals(origin.offset(1, 0, 1), first);
		assertEquals(origin.offset(-1, 1, -1), second);
		BlockPos third = offset(origin, 2, -2, 2);
		assertSame(third, first, "the ring must wrap back to the first slot");
		assertEquals(origin.offset(2, -2, 2), third, "wrapped slot must carry the fresh content");
	}

	@Test
	void coordinateSnapshotsOfALiveSlotSurviveLaterRingGrants() {
		// Models a sink like LevelChunk.setBlockState / BlockEntity's immutable() copy: the sink
		// reads the coordinates out of the granted position and must never observe a later grant
		// rewriting them while it still holds them.
		BlockPos origin = new BlockPos(-33, 44, -55);
		BlockPos live = offset(origin, 3, -1, 4);
		int snapshotX = live.getX();
		int snapshotY = live.getY();
		int snapshotZ = live.getZ();
		long snapshotLong = live.asLong();

		BlockPos otherSlot = offset(origin, -3, 2, -4);
		assertEquals(origin.offset(-3, 2, -4), otherSlot);
		assertEquals(snapshotX, live.getX(), "live slot x must not change while another slot serves");
		assertEquals(snapshotY, live.getY(), "live slot y must not change while another slot serves");
		assertEquals(snapshotZ, live.getZ(), "live slot z must not change while another slot serves");
		assertEquals(snapshotLong, live.asLong(), "live slot packed long must not change");

		// The slot itself is eventually reused by design: sinks are contractually forbidden from
		// retaining the reference past the query (verified in bytecode for every dungeon sink).
		BlockPos reused = offset(origin, 0, -2, 1);
		assertSame(reused, live, "the ring wraps after two grants");
		assertEquals(origin.offset(0, -2, 1), reused);
	}

	@Test
	void disabledConfigFallsBackToFreshVanillaAllocations() throws ReflectiveOperationException {
		Object enabledConfig = CONFIG_FIELD.get(null);
		try {
			EphemeraConfig disabled = new EphemeraConfig();
			disabled.engineFastWorldgenNoise = false;
			CONFIG_FIELD.set(null, disabled);
			BlockPos origin = new BlockPos(5, -6, 7);
			BlockPos first = offset(origin, 1, 2, 3);
			BlockPos second = offset(origin, 1, 2, 3);
			assertEquals(origin.offset(1, 2, 3), first, "disabled path must match vanilla arithmetic");
			assertNotSame(first, second, "disabled path must allocate fresh positions");
		} finally {
			CONFIG_FIELD.set(null, enabledConfig);
		}
	}

	@Test
	void placeSignatureAndSafeSetBlockSinkStillMatchTheMixinTargets() throws ReflectiveOperationException {
		// initialize=false: these classes' <clinit> registers features into BuiltInRegistries,
		// which needs full game bootstrap; method reflection needs only the raw classes.
		ClassLoader loader = Wave7BMonsterRoomFeatureOffsetTest.class.getClassLoader();
		Class<?> featureClass = Class.forName("net.minecraft.world.level.levelgen.feature.Feature", false, loader);
		Class<?> roomClass = Class.forName("net.minecraft.world.level.levelgen.feature.MonsterRoomFeature", false, loader);
		assertTrue(featureClass.isAssignableFrom(roomClass), "MonsterRoomFeature must implement Feature");

		boolean placeFound = false;
		for (Method method : roomClass.getDeclaredMethods()) {
			Class<?>[] parameters = method.getParameterTypes();
			if (!method.getName().equals("place") || method.getReturnType() != boolean.class) {
				continue;
			}
			if (parameters.length == 1
					&& parameters[0].getName().equals(
						"net.minecraft.world.level.levelgen.feature.FeaturePlaceContext")) {
				placeFound = true; // 26.2 shape
			} else if (parameters.length == 4
					&& parameters[0].getName().equals("net.minecraft.world.level.WorldGenLevel")
					&& parameters[1].getName().equals("net.minecraft.world.level.chunk.ChunkGenerator")
					&& parameters[2].getName().equals("net.minecraft.util.RandomSource")
					&& parameters[3] == BlockPos.class) {
				placeFound = true; // 26.3 shape
			}
		}
		assertTrue(placeFound, "MonsterRoomFeature must declare one of the two targeted place signatures");

		Method safeSetBlock = null;
		for (Method method : featureClass.getDeclaredMethods()) {
			Class<?>[] parameters = method.getParameterTypes();
			if (method.getName().equals("safeSetBlock") && parameters.length == 4
					&& parameters[0].getName().equals("net.minecraft.world.level.WorldGenLevel")
					&& parameters[1] == BlockPos.class
					&& parameters[2].getName().equals("net.minecraft.world.level.block.state.BlockState")) {
				safeSetBlock = method;
				break;
			}
		}
		assertTrue(safeSetBlock != null, "Feature.safeSetBlock(WorldGenLevel, BlockPos, BlockState, Predicate) must exist");
	}
}
