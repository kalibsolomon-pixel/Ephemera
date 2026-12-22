package com.ephemera.render.terrain;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.jspecify.annotations.Nullable;

/**
 * Shared vertex memory for chunk sections. Each section starts on a page of {@link #PAGE_VERTICES}
 * vertices, so the vertex number alone tells the shader which section a vertex belongs to, and one
 * draw call can cover every section of an arena. Render thread only,
 * except for giving memory back.
 */
public final class SectionArena {
	static final int PAGE_SHIFT = 10;
	static final int PAGE_VERTICES = 1 << PAGE_SHIFT;
	/** The page table then takes 4 KB, a quarter of what every device allows for a uniform block. */
	static final int PAGES = 1024;

	private static final ArrayList<SectionArena> ARENAS = new ArrayList<>();
	private static final ConcurrentLinkedQueue<Slot> FREED = new ConcurrentLinkedQueue<>();

	/** One layer of one section. */
	public static final class Slot {
		final SectionArena arena;
		final int page;
		final int pages;
		final int indexCount;
		private boolean freed;

		Slot(SectionArena arena, int page, int pages, int indexCount) {
			this.arena = arena;
			this.page = page;
			this.pages = pages;
			this.indexCount = indexCount;
		}

		/** From any thread. The pages stay as they are until the next frame is prepared. */
		public void free() {
			if (freed) return;
			freed = true;
			FREED.add(this);
		}
	}

	final GpuBuffer vertices;
	final GpuBuffer table;
	final DrawList solid = new DrawList();
	final DrawList cutout = new DrawList();
	private final int stride;
	private final long[] taken = new long[PAGES / 64];
	private final ByteBuffer entries = ByteBuffer.allocateDirect(PAGES * 4).order(ByteOrder.nativeOrder());
	private int used;
	private int cursor;
	private boolean tableChanged;

	private SectionArena(int stride) {
		this.stride = stride;
		var device = RenderSystem.getDevice();
		this.vertices = device.createBuffer(() -> "Ephemera sections", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
			(long) PAGES * PAGE_VERTICES * stride);
		this.table = device.createBuffer(() -> "Ephemera section pages", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, PAGES * 4L);
	}

	static ArrayList<SectionArena> all() {
		return ARENAS;
	}

	/** Whether {@link #store} takes a layer of this size. */
	public static boolean fits(int bytes, int stride) {
		int pages = bytes / stride + PAGE_VERTICES - 1 >> PAGE_SHIFT;
		return pages > 0 && pages <= PAGES / 2;
	}

	/** Uploads a layer, or returns null when it does not fit into an arena at all. */
	public static @Nullable Slot store(ByteBuffer data, int stride, int indexCount, int sectionX, int sectionY, int sectionZ) {
		int vertexCount = data.remaining() / stride;
		int pages = vertexCount + PAGE_VERTICES - 1 >> PAGE_SHIFT;
		if (!fits(data.remaining(), stride)) return null;
		SectionArena arena = null;
		int page = -1;
		for (int i = 0; i < ARENAS.size() && page < 0; i++) {
			arena = ARENAS.get(i);
			if (arena.stride == stride && PAGES - arena.used >= pages) page = arena.find(pages);
		}
		if (page < 0) {
			arena = new SectionArena(stride);
			ARENAS.add(arena);
			page = 0;
		}
		arena.mark(page, pages, true);
		arena.used += pages;
		arena.cursor = page + pages;
		int entry = sectionX & 1023 | (sectionZ & 1023) << 10 | (sectionY & 4095) << 20;
		for (int i = page; i < page + pages; i++) arena.entries.putInt(i * 4, entry);
		arena.tableChanged = true;
		RenderSystem.getDevice().createCommandEncoder().writeToBuffer(
			arena.vertices.slice((long) page * PAGE_VERTICES * stride, data.remaining()), data);
		return new Slot(arena, page, pages, indexCount);
	}

	/** Between frames only: a prepared frame may still draw what was given back. */
	public static void releaseFreed() {
		for (Slot slot; (slot = FREED.poll()) != null; ) slot.arena.release(slot);
	}

	/** Before the render pass opens. */
	void uploadTable() {
		if (!tableChanged) return;
		tableChanged = false;
		RenderSystem.getDevice().createCommandEncoder().writeToBuffer(table.slice(), entries.duplicate().order(ByteOrder.nativeOrder()));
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
				table.close();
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
