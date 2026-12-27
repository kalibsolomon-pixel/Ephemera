package com.ephemera.render.terrain;

import com.ephemera.core.terrain.ClusterOrder;
import com.ephemera.core.terrain.FlatVisibilityMath;
import com.ephemera.core.terrain.RotatingGridMath.WindowState;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import org.joml.Vector3d;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/** Owned by exactly one thread, except for the separately synchronized propagation inbox. */
final class FlatGraphBuffer {
	private static final Direction[] DIRECTIONS = Direction.values();
	private static final MethodHandle UPDATE_UPLOAD_TIME = uploadTimeMethod();

	final int width, height, minY, radius;
	final FlatVisibilityMath bfs;
	final ClusterOrder order;
	final long[] occupied, nodes;
	final LongOpenHashSet expected;
	private RotatingSectionStorage.Value[] values;
	private final long[] seeds;
	private final int[] emptySlots, events;
	private final boolean[] scheduled;
	private final long[] scheduledNodes;
	private final Vector3d corner = new Vector3d(), ray = new Vector3d();
	private int eventCount, emptyCount, blockX, blockZ;
	private double x, y, z;
	private boolean smartCull;
	int cx, cy, cz;
	WindowState window;
	int visibleCount;

	FlatGraphBuffer(RotatingSectionStorageFastAccess storage) {
		width = storage.ephemera$gridXZ();
		height = storage.ephemera$gridY();
		minY = storage.ephemera$minY();
		radius = width / 2;
		values = storage.ephemera$values();
		int size = values.length, columns = width * width;
		bfs = new FlatVisibilityMath(size, columns);
		order = new ClusterOrder(width, height, minY);
		expected = new LongOpenHashSet(columns);
		nodes = new long[size];
		occupied = new long[order.x.length];
		seeds = new long[columns];
		emptySlots = new int[size];
		events = new int[size];
		scheduledNodes = new long[size];
		scheduled = new boolean[size];
	}

	boolean matchesShape(RotatingSectionStorageFastAccess storage) {
		RotatingSectionStorage.Value[] nextValues = storage.ephemera$values();
		return values != null && nextValues != null
			&& width == storage.ephemera$gridXZ()
			&& height == storage.ephemera$gridY()
			&& minY == storage.ephemera$minY()
			&& values.length == nextValues.length;
	}

	void rebind(RotatingSectionStorageFastAccess storage) {
		values = storage.ephemera$values();
		window = null;
		visibleCount = 0;
		emptyCount = 0;
		expected.clear();
		Arrays.fill(occupied, 0L);
		bfs.reset();
		while (eventCount != 0) scheduled[events[--eventCount]] = false;
	}

	void detachValues() {
		values = null;
		window = null;
		visibleCount = 0;
		emptyCount = 0;
		expected.clear();
		Arrays.fill(occupied, 0L);
		while (eventCount != 0) scheduled[events[--eventCount]] = false;
	}

	RenderSection section(int slot) {
		return (RenderSection) values[slot];
	}

	void prepare(WindowState current, CameraRenderState camera) {
		window = current;
		blockX = camera.blockPos.getX();
		blockZ = camera.blockPos.getZ();
		cx = blockX >> 4;
		cy = camera.blockPos.getY() >> 4;
		cz = blockZ >> 4;
		setCamera(camera);
		while (eventCount != 0) scheduled[events[--eventCount]] = false;
	}

	void setCamera(CameraRenderState camera) {
		x = camera.pos.x;
		y = camera.pos.y;
		z = camera.pos.z;
		smartCull = camera.smartCull;
	}

	void schedule(RenderSection section) {
		RotatingSectionStorage.Value[] vals = values;
		if (vals == null) return;
		int slot = section.index;
		if (slot < 0 || slot >= vals.length || vals[slot] != section) return;
		scheduledNodes[slot] = section.getSectionNode();
		if (!scheduled[slot]) {
			events[eventCount++] = slot;
			scheduled[slot] = true;
		}
	}

	boolean drainEvents() {
		if (eventCount == 0) return false;
		for (int i = 0; i < eventCount; i++) {
			int slot = events[i];
			scheduled[slot] = false;
			if (scheduledNodes[slot] == nodes[slot]) bfs.revisit(slot);
		}
		eventCount = 0;
		return true;
	}

	void rebuild(LongOpenHashSet empty, LongOpenHashSet loaded) {
		rebuild(empty, loaded, null);
	}

	boolean rebuild(LongOpenHashSet empty, LongOpenHashSet loaded, @Nullable AtomicBoolean cancel) {
		if (cancel != null && cancel.get()) return false;
		order.rebuild(window, cy);
		if (cancel != null && cancel.get()) return false;
		Arrays.fill(occupied, 0L);
		visibleCount = emptyCount = 0;
		expected.clear();
		bfs.reset();
		int start = slot(cx, cy, cz);
		if (start >= 0) discover(start, cx, cy, cz, 0, 0, 0);
		else if (!seedBoundary(cancel)) return false;
		return expand(empty, loaded, cancel);
	}

	private int slot(int sx, int sy, int sz) {
		return FlatVisibilityMath.slot(sx, sy, sz, width, height, minY, window);
	}

	private void discover(int slot, int sx, int sy, int sz, int source, int path, int step) {
		nodes[slot] = SectionPos.asLong(sx, sy, sz);
		bfs.discover(slot, source, path, step);
	}

	private boolean seedBoundary(@Nullable AtomicBoolean cancel) {
		int sy = cy < minY ? minY : minY + height - 1;
		int vertical = 1 << (cy < minY ? Direction.UP : Direction.DOWN).ordinal();
		int count = 0;
		for (int dx = -radius; dx <= radius; dx++) {
			if (cancel != null && cancel.get()) return false;
			for (int dz = -radius; dz <= radius; dz++) {
				if (!ChunkTrackingView.isInViewDistance(cx, cz, radius, cx + dx, cz + dz)) continue;
				int index = (dx + radius) * width + dz + radius;
				seeds[count++] = FlatVisibilityMath.seedKey(cx + dx, cz + dz, blockX, blockZ, index);
			}
		}
		if (cancel != null && cancel.get()) return false;
		Arrays.sort(seeds, 0, count);
		for (int i = 0; i < count; i++) {
			if (cancel != null && (i & 127) == 0 && cancel.get()) return false;
			int index = (int) seeds[i];
			int dx = index / width - radius, dz = index % width - radius;
			int path = vertical;
			if (dx != 0) path |= 1 << (dx > 0 ? Direction.EAST : Direction.WEST).ordinal();
			if (dz != 0) path |= 1 << (dz > 0 ? Direction.SOUTH : Direction.NORTH).ordinal();
			int slot = slot(cx + dx, sy, cz + dz);
			if (slot >= 0) discover(slot, cx + dx, sy, cz + dz, vertical, path, 0);
		}
		return true;
	}

	private int column(long chunk) {
		return (ChunkPos.getZ(chunk) - window.minZ()) * width + ChunkPos.getX(chunk) - window.minX();
	}

	void resume(long chunk, SectionOcclusionGraph graph) {
		if (!expected.remove(chunk)) return;
		int column = column(chunk);
		for (int slot; (slot = bfs.takeWaiting(column)) >= 0;) {
			RenderSection section = section(slot);
			if (section.getSectionNode() == nodes[slot]) graph.schedulePropagationFrom(section);
		}
	}

	void expand(LongOpenHashSet empty, LongOpenHashSet loaded) {
		expand(empty, loaded, null);
	}

	boolean expand(LongOpenHashSet empty, LongOpenHashSet loaded, @Nullable AtomicBoolean cancel) {
		int polled = 0;
		for (int slot; (slot = bfs.poll()) >= 0;) {
			if (cancel != null && (++polled & 127) == 0 && cancel.get()) {
				return false;
			}
			long node = nodes[slot];
			RenderSection section = section(slot);
			if (section.getSectionNode() != node) continue;
			long chunk = ChunkPos.fromSectionNode(node);
			if (!loaded.contains(chunk)) {
				if (bfs.defer(column(chunk), slot)) expected.add(chunk);
				continue;
			}
			SectionMesh mesh = section.getSectionMesh();
			if (empty.contains(node)) {
				if (mesh == CompiledSectionMesh.UNCOMPILED) {
					emptySlots[emptyCount++] = slot;
					mesh = CompiledSectionMesh.EMPTY;
				}
			} else {
				int at = order.position[slot];
				if (at >= 0 && (occupied[at >>> 6] & (1L << at)) == 0) {
					occupied[at >>> 6] |= 1L << at;
					visibleCount++;
				}
			}
			int sx = SectionPos.x(node), sy = SectionPos.y(node), sz = SectionPos.z(node);
			boolean march = smartCull && FlatVisibilityMath.advanced(sx - cx, sy - cy, sz - cz);
			int path = bfs.path(slot), incoming = bfs.incoming(slot);
			for (int d = 0; d < DIRECTIONS.length; d++) {
				if (smartCull && (path & (1 << (d ^ 1))) != 0) continue;
				Direction dir = DIRECTIONS[d];
				int nx = sx + dir.getStepX(), ny = sy + dir.getStepY(), nz = sz + dir.getStepZ();
				int next = slot(nx, ny, nz);
				if (next < 0 || Math.abs(ny - cy) > radius
						|| !ChunkTrackingView.isInViewDistance(cx, cz, radius, nx, nz)) continue;
				if (smartCull && incoming != 0 && !allows(mesh, incoming, dir)) continue;
				// The march starts on the current section, before crossing the outgoing face.
				if (march && !clearRay(sx, sy, sz, dir.getAxis())) continue;
				discover(next, nx, ny, nz, 1 << d, path | (1 << d), bfs.step(slot) + 1);
			}
		}
		return true;
	}

	private static boolean allows(SectionMesh mesh, int incoming, Direction out) {
		if (mesh == CompiledSectionMesh.EMPTY) return true;
		while (incoming != 0) {
			if (mesh.facesCanSeeEachother(DIRECTIONS[Integer.numberOfTrailingZeros(incoming) ^ 1], out)) return true;
			incoming &= incoming - 1;
		}
		return false;
	}

	private boolean clearRay(int nx, int ny, int nz, Direction.Axis axis) {
		corner.set(FlatVisibilityMath.corner(nx, cx, axis == Direction.Axis.X),
			FlatVisibilityMath.corner(ny, cy, axis == Direction.Axis.Y),
			FlatVisibilityMath.corner(nz, cz, axis == Direction.Axis.Z));
		ray.set(x, y, z).sub(corner).normalize().mul(28.0);
		while (corner.distanceSquared(x, y, z) > 3600.0) {
			corner.add(ray);
			if (corner.y < (minY << 4) || corner.y > ((minY + height) << 4) - 1) break;
			if (!bfs.seen(slot(Mth.floor(corner.x) >> 4, Mth.floor(corner.y) >> 4, Mth.floor(corner.z) >> 4))) return false;
		}
		return true;
	}

	// Publish the worker's empty-section CAS operations only after validating the window.
	void applyEmpty(LongOpenHashSet empty) {
		for (int i = 0; i < emptyCount; i++) {
			int slot = emptySlots[i];
			RenderSection section = section(slot);
			if (section.getSectionNode() == nodes[slot] && empty.contains(nodes[slot])
					&& section.sectionMesh.compareAndSet(CompiledSectionMesh.UNCOMPILED, CompiledSectionMesh.EMPTY)
					&& UPDATE_UPLOAD_TIME != null) {
				try {
					UPDATE_UPLOAD_TIME.invokeExact(section);
				} catch (Throwable e) {
					throw new IllegalStateException(e);
				}
			}
		}
		emptyCount = 0;
	}

	private static MethodHandle uploadTimeMethod() {
		try {
			return MethodHandles.publicLookup().findVirtual(RenderSection.class, "updateUploadTime", MethodType.methodType(void.class));
		} catch (NoSuchMethodException ignored) {
			return null; // 26.2
		} catch (IllegalAccessException e) {
			throw new IllegalStateException(e);
		}
	}
}
