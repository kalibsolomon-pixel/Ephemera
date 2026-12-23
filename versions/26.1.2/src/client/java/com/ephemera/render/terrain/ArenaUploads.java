package com.ephemera.render.terrain;

import com.ephemera.core.terrain.QuadBuckets;
import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/** Built layers on their way from the section builders to an arena. */
public final class ArenaUploads {
	/** Implemented by sections. Called on the render thread with the dispatcher locked. */
	public interface Target {
		void ephemera$uploaded(CompiledSectionMesh mesh, ChunkSectionLayer layer);

		/** Whether the section moved or got a newer mesh since this one was asked for. */
		boolean ephemera$outdated(Mesh mesh);

		/** Frees a mesh that is outdated. */
		void ephemera$drop(CompiledSectionMesh mesh);
	}

	/** Implemented by compile tasks and the meshes they build. */
	public interface Ordered {
		/** Position among everything asked of the section, from 1. */
		int ephemera$order();

		/** The section's place when the task was made. */
		long ephemera$node();

		void ephemera$order(int order, long node);
	}

	/** Implemented by built sections. */
	public interface Mesh extends ArenaSectionMesh, Ordered {
		boolean ephemera$closed();

		void ephemera$store(ChunkSectionLayer layer, SectionArena.Slot slot);

		/** Frees its places in the arenas. */
		void ephemera$release();

		/** Where the game stores a layer. Looked up once instead of in every frame. Render thread, dispatcher locked. */
		SectionRenderDispatcher.@Nullable RenderSectionBufferSlice ephemera$slice(SectionRenderDispatcher dispatcher, ChunkSectionLayer layer);

		void ephemera$forgetSlices();
	}

	/** Implemented by dispatchers. Each has its own, as a mod can draw two worlds at once. */
	public interface Owner {
		ArenaUploads ephemera$uploads();
	}

	private record Upload(Target target, CompiledSectionMesh mesh, ChunkSectionLayer layer, long address, int bytes,
			@Nullable QuadBuckets faces) {}

	/** About what the game holds back at most. Builders wait beyond it. */
	private static final long MAX_WAITING = 64L << 20;

	private final ArrayDeque<Upload> waiting = new ArrayDeque<>();
	/** Meshes with a layer in an arena that no section shows yet. Nothing else would free that memory. */
	private final ReferenceOpenHashSet<SectionMesh> unfinished = new ReferenceOpenHashSet<>();
	private long waitingBytes;
	private boolean closed;

	public static ArenaUploads of(SectionRenderDispatcher dispatcher) {
		return ((Owner) dispatcher).ephemera$uploads();
	}

	/** False when the builder has to try again later. The render thread never waits for itself. */
	public boolean add(Target target, CompiledSectionMesh mesh, ChunkSectionLayer layer, ByteBuffer vertices) {
		int bytes = vertices.remaining();
		boolean waits = !RenderSystem.isOnRenderThread();
		synchronized (this) {
			// The world was left. Its builders only have to finish.
			if (closed) return true;
			if (waits && waitingBytes > MAX_WAITING) return false;
			waitingBytes += bytes;
		}
		long address = MemoryUtil.nmemAllocChecked(bytes);
		MemoryUtil.memCopy(MemoryUtil.memAddress(vertices), address, bytes);
		QuadBuckets faces = FaceGroups.sort(layer, layer.vertexFormat(), MemoryUtil.memByteBuffer(address, bytes));
		synchronized (this) {
			if (!closed) {
				waiting.add(new Upload(target, mesh, layer, address, bytes, faces));
				return true;
			}
		}
		MemoryUtil.nmemFree(address);
		return true;
	}

	private synchronized @Nullable Upload next() {
		Upload upload = waiting.poll();
		if (upload != null) waitingBytes -= upload.bytes;
		return upload;
	}

	/** Render thread, between frames, with the dispatcher locked. */
	void upload() {
		for (Upload upload; (upload = next()) != null; ) {
			try {
				CompiledSectionMesh mesh = upload.mesh;
				Mesh arenaMesh = (Mesh) mesh;
				if (arenaMesh.ephemera$closed()) continue;
				if (upload.target.ephemera$outdated(arenaMesh)) {
					upload.target.ephemera$drop(mesh);
					continue;
				}
				int stride = upload.layer.vertexFormat().getVertexSize();
				long node = arenaMesh.ephemera$node();
				SectionArena.Slot slot = SectionArena.store(MemoryUtil.memByteBuffer(upload.address, upload.bytes), stride,
					upload.bytes / stride / 4 * 6, SectionPos.x(node), SectionPos.y(node), SectionPos.z(node), upload.faces);
				if (slot != null) {
					arenaMesh.ephemera$store(upload.layer, slot);
					synchronized (this) {
						unfinished.add(mesh);
					}
				}
				upload.target.ephemera$uploaded(mesh, upload.layer);
			} finally {
				MemoryUtil.nmemFree(upload.address);
			}
		}
	}

	/** Any thread: a section shows the mesh now, or freed it. */
	public synchronized void finished(SectionMesh mesh) {
		unfinished.remove(mesh);
	}

	/**
	 * Render thread, with the dispatcher locked: the world is closed, so nothing that still waits will be
	 * drawn. Builders may still hold the meshes, so these only lose their memory.
	 */
	public synchronized void discard() {
		closed = true;
		for (Upload upload; (upload = waiting.poll()) != null; ) MemoryUtil.nmemFree(upload.address);
		waitingBytes = 0;
		for (SectionMesh mesh : unfinished) ((Mesh) mesh).ephemera$release();
		unfinished.clear();
	}
}
