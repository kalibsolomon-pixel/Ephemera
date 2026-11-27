package com.ephemera.mixin.client.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.terrain.RotatingGridMath;
import com.ephemera.engine.client.ClientChunkCacheFastAccess;
import com.ephemera.engine.client.ClientChunkStorageFastLookup;
import com.ephemera.render.terrain.RotatingSectionStorageFastAccess;
import com.ephemera.render.terrain.SectionUpdateTrackerFrameCache;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Arrays;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Replaces 8 polymorphic {@code Level#getChunk(x, z, ChunkStatus.FULL, false)} calls per uncompiled
 * section inside {@link SectionUpdateTracker#hasAllNeighbors} with direct monomorphic lookups on
 * {@link ClientChunkStorageFastLookup} plus {@link LevelLightEngine#lightOnInColumn(long)}, and
 * memoizes column results across vertical sections within a single {@code LevelExtractor.extract}
 * pass (zero {@code CallbackInfoReturnable} allocation).
 */
@Mixin(SectionUpdateTracker.class)
abstract class SectionUpdateTrackerFastMixin implements SectionUpdateTrackerFrameCache {
	@Unique private static final int EPHEMERA$COL_CACHE_SIZE = 1024;
	@Unique private static final int EPHEMERA$STAMP_LIMIT = 0x40000000;

	@Shadow @Final private RotatingSectionStorage<SectionUpdateTracker.SectionDirtyState> storage;

	@Shadow
	private boolean doesChunkExistAt(ClientLevel level, long sectionNode) {
		throw new AssertionError();
	}

	@Unique private boolean ephemera$inExtractFrame;
	@Unique private int ephemera$frameStamp = 1;
	@Unique private ClientLevel ephemera$cachedLevel;
	@Unique private final long[] ephemera$colKeys = new long[EPHEMERA$COL_CACHE_SIZE];
	@Unique private final int[] ephemera$colStamps = new int[EPHEMERA$COL_CACHE_SIZE];
	@Unique private final long[] ephemera$unitKeys = new long[EPHEMERA$COL_CACHE_SIZE];
	@Unique private final int[] ephemera$unitStamps = new int[EPHEMERA$COL_CACHE_SIZE];

	@Override
	public void ephemera$beginExtractFrame() {
		int next = this.ephemera$frameStamp + 1;
		if (next >= EPHEMERA$STAMP_LIMIT || next <= 0) {
			Arrays.fill(this.ephemera$colStamps, 0);
			Arrays.fill(this.ephemera$unitStamps, 0);
			next = 1;
		}
		this.ephemera$frameStamp = next;
		this.ephemera$cachedLevel = null;
		this.ephemera$inExtractFrame = true;
	}

	@Override
	public void ephemera$endExtractFrame() {
		this.ephemera$inExtractFrame = false;
		this.ephemera$cachedLevel = null;
	}

	@Override
	public boolean ephemera$collectDirtyVisible(
		Object[] visibleElements,
		int size,
		ObjectArrayList<SectionRenderDispatcher.RenderSection> out
	) {
		out.clear();
		if (size <= 0) {
			return true;
		}
		if (!(this.storage instanceof RotatingSectionStorageFastAccess fast)) {
			return false;
		}
		RotatingGridMath.WindowState w = fast.ephemera$window();
		RotatingSectionStorage.Value[] vals = fast.ephemera$values();
		if (w == null || vals == null) {
			return false;
		}
		int minY = fast.ephemera$minY();
		int gridY = fast.ephemera$gridY();
		int gridXZ = fast.ephemera$gridXZ();
		int minX = w.minX();
		int minZ = w.minZ();
		int baseX = w.baseXMod();
		int baseZ = w.baseZMod();
		for (int i = 0; i < size; i++) {
			SectionRenderDispatcher.RenderSection section =
				(SectionRenderDispatcher.RenderSection) visibleElements[i];
			long node = section.getSectionNode();
			int dy = SectionPos.y(node) - minY;
			if (Integer.compareUnsigned(dy, gridY) >= 0) {
				continue;
			}
			int dx = SectionPos.x(node) - minX;
			if (Integer.compareUnsigned(dx, gridXZ) >= 0) {
				continue;
			}
			int dz = SectionPos.z(node) - minZ;
			if (Integer.compareUnsigned(dz, gridXZ) >= 0) {
				continue;
			}
			int gx = baseX + dx;
			if (gx >= gridXZ) {
				gx -= gridXZ;
			}
			int gz = baseZ + dz;
			if (gz >= gridXZ) {
				gz -= gridXZ;
			}
			SectionUpdateTracker.SectionDirtyState state =
				(SectionUpdateTracker.SectionDirtyState) vals[(gz * gridY + dy) * gridXZ + gx];
			if (state != null && state.isDirty()) {
				out.add(section);
			}
		}
		return true;
	}

	@Unique
	private static boolean ephemera$neighborReady(ClientChunkStorageFastLookup storage, LevelLightEngine lightEngine, int x, int z) {
		return storage.ephemera$getChunkIfValid(x, z) != null
			&& lightEngine.lightOnInColumn(SectionPos.getZeroNode(x, z));
	}

	@Unique
	private boolean ephemera$cachedNeighborReady(
		ClientChunkStorageFastLookup storage,
		LevelLightEngine lightEngine,
		int x,
		int z,
		int stamp
	) {
		long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
		int slot = (x & 31) | ((z & 31) << 5);
		int st = this.ephemera$unitStamps[slot];
		if ((st >>> 1) == stamp && this.ephemera$unitKeys[slot] == key) {
			return (st & 1) != 0;
		}
		boolean ok = storage.ephemera$getChunkIfValid(x, z) != null
			&& lightEngine.lightOnInColumn(SectionPos.getZeroNode(x, z));
		this.ephemera$unitKeys[slot] = key;
		this.ephemera$unitStamps[slot] = (stamp << 1) | (ok ? 1 : 0);
		return ok;
	}

	/**
	 * @author Ephemera
	 * @reason Monomorphic chunk storage + light readiness check with single-frame per-column memoization and zero boxing.
	 */
	@Overwrite
	public boolean hasAllNeighbors(ClientLevel level, long sectionNode) {
		if (!EphemeraCommon.config().engineFastChunkLookup
			|| !(level.getChunkSource() instanceof ClientChunkCacheFastAccess access)) {
			return this.doesChunkExistAt(level, SectionPos.offset(sectionNode, Direction.WEST))
				&& this.doesChunkExistAt(level, SectionPos.offset(sectionNode, Direction.NORTH))
				&& this.doesChunkExistAt(level, SectionPos.offset(sectionNode, Direction.EAST))
				&& this.doesChunkExistAt(level, SectionPos.offset(sectionNode, Direction.SOUTH))
				&& this.doesChunkExistAt(level, SectionPos.offset(sectionNode, -1, 0, -1))
				&& this.doesChunkExistAt(level, SectionPos.offset(sectionNode, -1, 0, 1))
				&& this.doesChunkExistAt(level, SectionPos.offset(sectionNode, 1, 0, -1))
				&& this.doesChunkExistAt(level, SectionPos.offset(sectionNode, 1, 0, 1));
		}
		ClientChunkStorageFastLookup storage = access.ephemera$storageLookup();
		if (storage == null) {
			return false;
		}
		int cx = SectionPos.x(sectionNode);
		int cz = SectionPos.z(sectionNode);
		if (this.ephemera$inExtractFrame) {
			if (this.ephemera$cachedLevel != level) {
				if (this.ephemera$cachedLevel != null) {
					this.ephemera$beginExtractFrame();
				}
				this.ephemera$cachedLevel = level;
			}
			long key = ((long) cx << 32) | (cz & 0xFFFFFFFFL);
			int slot = (cx & 31) | ((cz & 31) << 5);
			int stamp = this.ephemera$frameStamp;
			int st = this.ephemera$colStamps[slot];
			if ((st >>> 1) == stamp && this.ephemera$colKeys[slot] == key) {
				return (st & 1) != 0;
			}
			LevelLightEngine light = level.getLightEngine();
			boolean ok = ephemera$cachedNeighborReady(storage, light, cx - 1, cz, stamp)
				&& ephemera$cachedNeighborReady(storage, light, cx, cz - 1, stamp)
				&& ephemera$cachedNeighborReady(storage, light, cx + 1, cz, stamp)
				&& ephemera$cachedNeighborReady(storage, light, cx, cz + 1, stamp)
				&& ephemera$cachedNeighborReady(storage, light, cx - 1, cz - 1, stamp)
				&& ephemera$cachedNeighborReady(storage, light, cx - 1, cz + 1, stamp)
				&& ephemera$cachedNeighborReady(storage, light, cx + 1, cz - 1, stamp)
				&& ephemera$cachedNeighborReady(storage, light, cx + 1, cz + 1, stamp);
			this.ephemera$colKeys[slot] = key;
			this.ephemera$colStamps[slot] = (stamp << 1) | (ok ? 1 : 0);
			return ok;
		}
		LevelLightEngine light = level.getLightEngine();
		return ephemera$neighborReady(storage, light, cx - 1, cz)
			&& ephemera$neighborReady(storage, light, cx, cz - 1)
			&& ephemera$neighborReady(storage, light, cx + 1, cz)
			&& ephemera$neighborReady(storage, light, cx, cz + 1)
			&& ephemera$neighborReady(storage, light, cx - 1, cz - 1)
			&& ephemera$neighborReady(storage, light, cx - 1, cz + 1)
			&& ephemera$neighborReady(storage, light, cx + 1, cz - 1)
			&& ephemera$neighborReady(storage, light, cx + 1, cz + 1);
	}
}
