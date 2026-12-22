package com.ephemera.engine.chunk;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.DuplicatedByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.function.Supplier;

/** Packet-owned containers. The server and the imported chunk detach on their first subsequent write. */
public final class LocalChunkSnapshot {
	private final Connection connection;
	private final MinecraftServer server;
	private final LevelChunkSection[] sections;
	private final int[] sectionSizes;
	private final Object biomeRegistry;
	private final long position;
	private final int minY, size;
	private volatile byte[] serialized;
	private boolean delivered, consumed;

	LocalChunkSnapshot(LevelChunk chunk, Connection connection, MinecraftServer server) {
		this.connection = connection;
		this.server = server;
		position = chunk.getPos().pack();
		minY = chunk.getMinY();
		biomeRegistry = chunk.getLevel().registryAccess().lookupOrThrow(Registries.BIOME);
		LevelChunkSection[] source = chunk.getSections();
		sections = new LevelChunkSection[source.length];
		sectionSizes = new int[source.length];
		int total = 0;
		for (int i = 0; i < source.length; i++) {
			sections[i] = source[i].copy();
			int s = sections[i].getSerializedSize();
			sectionSizes[i] = s;
			total += s;
		}
		size = total;
	}

	synchronized boolean admit(Connection destination) {
		if (delivered || serialized != null || connection != destination || !LocalChunkTransfer.eligible(connection, server)) return false;
		delivered = true;
		return true;
	}

	synchronized FriendlyByteBuf open() {
		if (!delivered || consumed || serialized != null || !LocalChunkTransfer.eligible(connection, server)) return null;
		consumed = true;
		return new Reader(this);
	}

	/** Public packet reads and every encoding attempt receive the same normal, mutable packet bytes. */
	public synchronized byte[] bytes() {
		if (serialized == null) {
			byte[] bytes = new byte[size];
			FriendlyByteBuf writer = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes).writerIndex(0));
			for (LevelChunkSection section : sections) section.write(writer);
			if (writer.writerIndex() != size) throw new IllegalStateException("Chunk snapshot size mismatch");
			serialized = bytes;
		}
		return serialized;
	}

	public static final class Reader extends FriendlyByteBuf {
		private final LocalChunkSnapshot snapshot;
		private int index, offset;
		private Registry<Biome> targetBiomes;
		private boolean sameBiomes;

		private Reader(LocalChunkSnapshot snapshot) {
			super(new LazyBytes(snapshot.size, snapshot::bytes));
			this.snapshot = snapshot;
		}

		public boolean readSection(LevelChunk target, LevelChunkSection section) {
			if (snapshot.serialized != null || readerIndex() != offset || writerIndex() != snapshot.size
					|| index >= snapshot.sections.length || target.getSections().length != snapshot.sections.length
					|| target.getSections()[index] != section || target.getPos().pack() != snapshot.position
					|| target.getMinY() != snapshot.minY) return false;
			if (index == 0) {
				targetBiomes = target.getLevel().registryAccess().lookupOrThrow(Registries.BIOME);
				sameBiomes = snapshot.biomeRegistry == targetBiomes;
			}
			int sectionIndex = index++;
			LevelChunkSection source = snapshot.sections[sectionIndex];
			((LocalChunkTransferAccess.Section) (Object) section).ephemera$importSection(source, target, targetBiomes, sameBiomes);
			offset += snapshot.sectionSizes[sectionIndex];
			readerIndex(offset);
			return true;
		}
	}

	/**
	 * Keep valid reader/writer indices even on the internal fast path. DuplicatedByteBuf
	 * delegates storage access through unwrap(), so an unexpected byte consumer (including
	 * a partial read after direct imports) materializes the original packet on first touch.
	 */
	@SuppressWarnings("deprecation")
	static final class LazyBytes extends DuplicatedByteBuf {
		private final Supplier<byte[]> bytes;
		private ByteBuf backing;

		LazyBytes(int size, Supplier<byte[]> bytes) {
			super(Unpooled.EMPTY_BUFFER);
			this.bytes = bytes;
			maxCapacity(size);
			setIndex(0, size);
		}

		@Override public int capacity() { return maxCapacity(); }

		@Override
		public ByteBuf unwrap() {
			if (bytes == null) return Unpooled.EMPTY_BUFFER; // superclass construction
			if (backing == null) backing = Unpooled.wrappedBuffer(bytes.get());
			return backing;
		}
	}
}
