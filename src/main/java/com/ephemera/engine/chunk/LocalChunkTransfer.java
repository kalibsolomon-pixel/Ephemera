package com.ephemera.engine.chunk;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.diagnostics.MixinHealth;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.local.LocalChannel;
import io.netty.handler.flow.FlowControlHandler;
import io.netty.handler.flush.FlushConsolidationHandler;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketDecoder;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Opt in per packet, never per process or per network protocol. */
public final class LocalChunkTransfer {
	private static final String NAME = "ephemera_local_chunks";
	private static final AtomicBoolean LOGGED_ACTIVE = new AtomicBoolean();
	private static final ThreadLocal<Scope> SCOPE = new ThreadLocal<>();
	private static final String[] REQUIRED = {
		"LocalChunkBlockEntityMixin", "LocalChunkCodecMixin", "LocalChunkConnectionMixin",
		"LocalChunkConsumerMixin", "LocalChunkImportMixin", "LocalChunkListenerMixin",
		"LocalChunkPacketDataMixin", "LocalChunkPacketMixin", "LocalChunkSectionMixin", "LocalChunkSenderMixin",
		"PalettedContainerCopyInvoker", "PalettedContainerFastMixin", "PalettedContainerDataCowMixin", "LightPacketOwnershipMixin"
	};

	private LocalChunkTransfer() {}

	private record Scope(Connection connection, MinecraftServer server, LevelChunk chunk) {}

	public static boolean beginCapture(ServerGamePacketListenerImpl listener, ServerLevel level, LevelChunk chunk) {
		if (!((Object) listener instanceof LocalChunkTransferAccess.Listener access)
				|| !eligible(access.ephemera$connection(), level.getServer()) || SCOPE.get() != null) {
			return false;
		}
		SCOPE.set(new Scope(access.ephemera$connection(), level.getServer(), chunk));
		return true;
	}

	public static void endCapture() {
		SCOPE.remove();
	}

	public static ClientboundLevelChunkWithLightPacket create(ServerGamePacketListenerImpl listener, ServerLevel level,
			LevelChunk chunk, LevelLightEngine engine, BitSet sky, BitSet block) {
		if (!beginCapture(listener, level, chunk)) {
			return new ClientboundLevelChunkWithLightPacket(chunk, engine, sky, block);
		}
		try {
			return new ClientboundLevelChunkWithLightPacket(chunk, engine, sky, block);
		} finally {
			endCapture();
		}
	}

	public static boolean capturing() {
		return SCOPE.get() != null;
	}

	public static LocalChunkSnapshot capture(LevelChunk chunk) {
		Scope scope = SCOPE.get();
		if (scope == null || scope.chunk != chunk) return null;
		return new LocalChunkSnapshot(chunk, scope.connection, scope.server);
	}

	public static FriendlyByteBuf read(ClientboundLevelChunkPacketData data) {
		if ((Object) data instanceof LocalChunkTransferAccess access) {
			LocalChunkSnapshot snapshot = access.ephemera$snapshot();
			if (snapshot != null) {
				FriendlyByteBuf reader = snapshot.open();
				if (reader != null) return reader;
			}
		}
		return data.getReadBuffer();
	}

	static boolean eligible(Connection connection, MinecraftServer server) {
		var config = EphemeraCommon.config();
		if (!config.engineDirectLocalChunkTransfer || !config.engineFastPalettedStorage
				|| !privateLocal(connection.isMemoryConnection(), server.isDedicatedServer(),
					server.isSingleplayer(), server.isPublished()) || !Compatibility.CLEAN) return false;
		for (String mixin : REQUIRED) if (!MixinHealth.isConfirmedApplied(mixin)) return false;
		return true;
	}

	static boolean privateLocal(boolean memory, boolean dedicated, boolean singleplayer, boolean published) {
		return memory && !dedicated && singleplayer && !published;
	}

	// Resolve client-only classes lazily, after confirming this is a local, integrated connection.
	private static final class Compatibility {
		static final boolean CLEAN = inspect();

		private static boolean inspect() {
			try {
				ClassLoader loader = LocalChunkTransfer.class.getClassLoader();
				Class<?>[] types = {
					Connection.class, PacketEncoder.class, PacketDecoder.class, PlayerChunkSender.class,
					ServerGamePacketListenerImpl.class, ServerGamePacketListenerImpl.class.getSuperclass(),
					ClientboundLevelChunkPacketData.class, ClientboundLevelChunkWithLightPacket.class,
					ClientboundLightUpdatePacketData.class, LevelChunk.class, LevelChunkSection.class, PalettedContainer.class,
					Class.forName("net.minecraft.world.level.chunk.PalettedContainer$Data", false, loader),
					Class.forName("net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData$BlockEntityInfo", false, loader),
					Class.forName("net.minecraft.client.multiplayer.ClientPacketListener", false, loader),
					Class.forName("net.minecraft.client.multiplayer.ClientChunkCache", false, loader)
				};
				for (Class<?> type : types) if (!clean(type)) return false;
				return true;
			} catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
				return false;
			}
		}
	}

	static boolean clean(Class<?> type) {
		for (Method method : type.getDeclaredMethods()) {
			MixinMerged merged = method.getAnnotation(MixinMerged.class);
			// Includes foreign field accessors: the backing array is lazy on this path.
			if (merged != null && !trustedMixin(merged.mixin())) return false;
		}
		return true;
	}

	static boolean trustedMixin(String name) {
		return name != null && name.startsWith("com.ephemera.");
	}

	public static void configure(Connection connection, Channel channel, ProtocolInfo<?> protocol) {
		if (!(channel instanceof LocalChannel local) || !connection.isMemoryConnection()
				|| protocol.flow() != PacketFlow.CLIENTBOUND) return;
		ChannelPipeline pipeline = channel.pipeline();
		if (pipeline.get(NAME) instanceof DirectHandler) pipeline.remove(NAME);
		if (protocol.id() != ConnectionProtocol.PLAY || !(pipeline.get("encoder") instanceof PacketEncoder<?>)
				|| !EphemeraCommon.config().engineDirectLocalChunkTransfer) return;
		try {
			Field field = LocalChannel.class.getDeclaredField("peer");
			if (!field.trySetAccessible() || !(field.get(local) instanceof LocalChannel peer)) return;
			pipeline.addAfter("encoder", NAME, new DirectHandler(connection, peer));
		} catch (ReflectiveOperationException | RuntimeException unavailable) {
			// A different Netty transport/layout uses the regular serializer.
		}
	}

	static boolean vanillaPipeline(ChannelPipeline pipeline) {
		// Pipeline.iterator() copies every entry into a LinkedHashMap. Only names are needed here.
		List<String> names = pipeline.names();
		for (int i = 0; i < names.size(); i++) {
			String name = names.get(i);
			ChannelHandler handler = pipeline.get(name);
			if (handler == null) continue; // Netty's synthetic tail context
			if (handler instanceof DirectHandler || handler.getClass() == FlowControlHandler.class
					|| (handler.getClass() == FlushConsolidationHandler.class && "ephemera_flush".equals(name))
					|| handler.getClass().getName().startsWith("net.minecraft.network.")) continue;
			return false;
		}
		return true;
	}

	private static final class DirectHandler extends ChannelOutboundHandlerAdapter {
		private final Connection connection;
		private final LocalChannel peer;

		DirectHandler(Connection connection, LocalChannel peer) {
			this.connection = connection;
			this.peer = peer;
		}

		@Override
		public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
			if (message instanceof LocalChunkTransferAccess.Packet packet
					&& (Object) packet.ephemera$chunkData() instanceof LocalChunkTransferAccess data) {
				LocalChunkSnapshot snapshot = data.ephemera$snapshot();
				ChannelHandlerContext encoder = context.pipeline().context("encoder");
				if (snapshot != null && encoder != null && encoder.handler().getClass() == PacketEncoder.class
						&& peer.isActive() && peer.pipeline().get("decoder") instanceof PacketDecoder<?>
						&& vanillaPipeline(context.pipeline()) && vanillaPipeline(peer.pipeline()) && snapshot.admit(connection)) {
					// Skip only PacketEncoder. Preserve unbundling, ordering, the local frame handlers,
					// the original promise, the receiver's bundler and normal client dispatch.
					if (LOGGED_ACTIVE.compareAndSet(false, true)) {
						EphemeraCommon.LOGGER.info("Enabled direct singleplayer local chunk transfer");
					}
					encoder.write(message, promise);
					return;
				}
			}
			context.write(message, promise);
		}
	}
}
