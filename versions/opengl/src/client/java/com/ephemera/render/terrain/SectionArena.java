package com.ephemera.render.terrain;

import com.ephemera.core.terrain.QuadBuckets;
import com.ephemera.core.terrain.SectionVertexBaker;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.opengl.GlBuffer;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.jspecify.annotations.Nullable;

/**
 * Shared vertex memory for chunk sections. Positions are stored relative to one origin per arena, so to
 * the shader an arena is a single large section and one draw call can cover all of it. Render thread only,
 * except for giving memory back.
 */
public final class SectionArena {
	static final int PAGE_SHIFT = 10;
	static final int PAGE_VERTICES = 1 << PAGE_SHIFT;
	static final int PAGES = 1024;
	/** Sections from the origin to the farthest one. Positions stay below 1024, where a float resolves 1/16384 of a block. */
	static final int REACH = 60;

	private static final ArrayList<SectionArena> ARENAS = new ArrayList<>();
	private static final ConcurrentLinkedQueue<Slot> FREED = new ConcurrentLinkedQueue<>();
	private static final SectionVertexBaker MOVER = new SectionVertexBaker();

	/** One layer of one section. */
	public static final class Slot {
		final SectionArena arena;
		final int page;
		final int pages;
		final int indexCount;
		/** First block of the section. */
		final int x, y, z;
		/** Where the faces of each side are, if they are sorted. */
		final @Nullable QuadBuckets faces;
		private boolean freed;

		Slot(SectionArena arena, int page, int pages, int indexCount, int x, int y, int z, @Nullable QuadBuckets faces) {
			this.arena = arena;
			this.page = page;
			this.pages = pages;
			this.indexCount = indexCount;
			this.x = x;
			this.y = y;
			this.z = z;
			this.faces = faces;
		}

		/** From any thread. The pages stay as they are until the next frame is prepared. */
		public void free() {
			if (freed) return;
			freed = true;
			FREED.add(this);
		}
	}

	final GpuBuffer vertices;
	final DrawList solid = new DrawList();
	final DrawList cutout = new DrawList();
	/** The uniform of this frame. */
	int info = -1;
	/** The section all positions are relative to. */
	private int originX, originY, originZ;
	private final int stride;
	private final long[] taken = new long[PAGES / 64];
	private int used;
	private int cursor;

	private SectionArena(int stride) {
		this.stride = stride;
		this.vertices = RenderSystem.getDevice().createBuffer(() -> "Ephemera sections", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
			(long) PAGES * PAGE_VERTICES * stride);
	}

	static ArrayList<SectionArena> all() {
		return ARENAS;
	}

	int blockX() {
		return originX << 4;
	}

	int blockY() {
		return originY << 4;
	}

	int blockZ() {
		return originZ << 4;
	}

	/** Whether {@link #store} takes a layer of this size. */
	public static boolean fits(int bytes, int stride) {
		int pages = bytes / stride + PAGE_VERTICES - 1 >> PAGE_SHIFT;
		return pages > 0 && pages <= PAGES / 2;
	}

	static boolean reaches(int originX, int originY, int originZ, int x, int y, int z) {
		return Math.abs(x - originX) <= REACH && Math.abs(y - originY) <= REACH && Math.abs(z - originZ) <= REACH;
	}

	/**
	 * Uploads a layer, or returns null when it does not fit into an arena at all. Moves the positions in
	 * {@code data} to the arena's origin.
	 */
	public static @Nullable Slot store(ByteBuffer data, int stride, int indexCount, int sectionX, int sectionY, int sectionZ, @Nullable QuadBuckets faces) {
		int vertexCount = data.remaining() / stride;
		int pages = vertexCount + PAGE_VERTICES - 1 >> PAGE_SHIFT;
		if (!fits(data.remaining(), stride)) return null;
		SectionArena arena = null;
		int page = -1;
		for (int i = 0; i < ARENAS.size() && page < 0; i++) {
			arena = ARENAS.get(i);
			if (arena.stride != stride || PAGES - arena.used < pages) continue;
			if (arena.used == 0) arena.place(sectionX, sectionY, sectionZ);
			if (reaches(arena.originX, arena.originY, arena.originZ, sectionX, sectionY, sectionZ)) page = arena.find(pages);
		}
		if (page < 0) {
			arena = new SectionArena(stride);
			arena.place(sectionX, sectionY, sectionZ);
			ARENAS.add(arena);
			page = 0;
		}
		arena.mark(page, pages, true);
		arena.used += pages;
		arena.cursor = page + pages;
		MOVER.bake(data, vertexCount, stride, sectionX - arena.originX << 4, sectionY - arena.originY << 4, sectionZ - arena.originZ << 4, false);
		long offset = (long) page * PAGE_VERTICES * stride;
		if (!VertexStream.write(((GlBuffer) arena.vertices).handle, offset, data)) {
			RenderSystem.getDevice().createCommandEncoder().writeToBuffer(arena.vertices.slice(offset, data.remaining()), data);
		}
		return new Slot(arena, page, pages, indexCount, sectionX << 4, sectionY << 4, sectionZ << 4,
			faces != null && faces.quadCount() * 6 == indexCount ? faces : null);
	}

	/** An empty arena goes where the camera is, as the sections around it come next. */
	private void place(int x, int y, int z) {
		var camera = TerrainAccess.cameraBlock();
		originX = camera.getX() >> 4;
		originY = camera.getY() >> 4;
		originZ = camera.getZ() >> 4;
		if (reaches(originX, originY, originZ, x, y, z)) return;
		originX = x;
		originY = y;
		originZ = z;
	}

	/** Between frames only: a prepared frame may still draw what was given back. */
	public static void releaseFreed() {
		for (Slot slot; (slot = FREED.poll()) != null; ) slot.arena.release(slot);
	}

	private void release(Slot slot) {
		mark(slot.page, slot.pages, false);
		used -= slot.pages;
		if (used > 0) return;
		// Keep one empty arena, so standing at the edge of its size does not create one again and again.
		for (int i = 0; i < ARENAS.size(); i++) {
			SectionArena other = ARENAS.get(i);
			if (other != this && other.used == 0) {
				ARENAS.remove(this);
				vertices.close();
				solid.close();
				cutout.close();
				return;
			}
		}
	}

	/** The first run of free pages after the last upload, else the first at all. */
	private int find(int pages) {
		int found = find(cursor, PAGES, pages);
		return found >= 0 ? found : find(0, Math.min(PAGES, cursor + pages), pages);
	}

	private int find(int from, int to, int pages) {
		int run = 0;
		for (int i = from; i < to; i++) {
			long word = taken[i >> 6];
			if (word == -1L) {
				i |= 63;
				run = 0;
			} else if ((word >>> i & 1L) != 0L) {
				run = 0;
			} else if (++run == pages) {
				return i - pages + 1;
			}
		}
		return -1;
	}

	private void mark(int page, int pages, boolean take) {
		for (int i = page; i < page + pages; i++) {
			if (take) taken[i >> 6] |= 1L << i;
			else taken[i >> 6] &= ~(1L << i);
		}
	}
}
