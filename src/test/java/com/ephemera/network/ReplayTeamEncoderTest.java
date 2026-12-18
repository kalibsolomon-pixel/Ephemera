package com.ephemera.network;

import com.ephemera.engine.client.ReplayTeamEncoder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamEncoder;
import net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.Team;
import net.minecraft.world.scores.TeamColor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

final class ReplayTeamEncoderTest {
	@BeforeAll
	static void bootstrap() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	private final ReplayTeamEncoder replay = new ReplayTeamEncoder();
	private int encodes;
	private final StreamEncoder<ByteBuf, ClientboundSetPlayerTeamPacket> encoder = (output, packet) -> {
		encodes++;
		encodeVanilla(output, packet);
	};

	private static void encodeVanilla(ByteBuf output, ClientboundSetPlayerTeamPacket packet) {
		ClientboundSetPlayerTeamPacket.STREAM_CODEC.encode(new RegistryFriendlyByteBuf(output, RegistryAccess.EMPTY), packet);
	}

	private void compare(PlayerTeam team, boolean add) {
		var packet = ClientboundSetPlayerTeamPacket.createAddOrModifyPacket(team, add);
		ByteBuf expected = Unpooled.buffer();
		ByteBuf actual = Unpooled.buffer();
		try {
			encodeVanilla(expected, packet);
			replay.encode(encoder, actual, packet);
			assertEquals(expected, actual);
		} finally {
			expected.release();
			actual.release();
		}
	}

	@Test
	void repeatedKeyframesReuseTheOriginalBytesButMutationsCannotReuseStaleState() {
		var board = new Scoreboard();
		var team = board.addPlayerTeam("red");
		var rank = Component.literal("VIP").withStyle(ChatFormatting.RED);
		var prefix = Component.empty().append(rank);
		team.setPlayerPrefix(prefix);
		team.getPlayers().add("A");
		compare(team, true);
		compare(team, true);
		assertEquals(1, encodes);

		rank.withStyle(ChatFormatting.BOLD);
		compare(team, true);
		rank.append("!");
		compare(team, true);
		prefix.getSiblings().clear();
		compare(team, true);
		team.setPlayerSuffix(Component.literal("✦"));
		compare(team, true);
		team.setDisplayName(Component.literal("Red"));
		compare(team, true);
		team.getPlayers().add("B");
		compare(team, true);
		team.setColor(Optional.of(TeamColor.GOLD));
		compare(team, true);
		team.setNameTagVisibility(Team.Visibility.NEVER);
		compare(team, true);
		team.setCollisionRule(Team.CollisionRule.NEVER);
		compare(team, true);
		team.setAllowFriendlyFire(!team.isAllowFriendlyFire());
		compare(team, true);
		compare(team, false);
		compare(team, false);
		assertEquals(13, encodes);
	}

	@Test
	void unsupportedTextAndLargeTeamsUseTheOriginalCodec() {
		var team = new Scoreboard().addPlayerTeam("team");
		team.setDisplayName(Component.translatable("gameMode.survival"));
		compare(team, true);
		compare(team, true);
		team.setDisplayName(Component.literal("a".repeat(8192)));
		compare(team, true);
		compare(team, true);
		assertEquals(4, encodes);
	}

	@Test
	void largeMemberListsAndDeepComponentTreesAlwaysGoThroughTheCodec() {
		var team = new Scoreboard().addPlayerTeam("large");
		for (int i = 0; i < 33; i++) team.getPlayers().add("Player" + i);
		compare(team, true);
		compare(team, true);
		team.getPlayers().clear();
		var root = Component.literal("root");
		var last = root;
		for (int i = 0; i < 25; i++) {
			var child = Component.literal("child");
			last.append(child);
			last = child;
		}
		team.setPlayerPrefix(root);
		compare(team, true);
		compare(team, true);
		assertEquals(4, encodes);
	}

	@Test
	void cacheStaysBoundedButContinuesToRefreshExistingTeams() {
		var board = new Scoreboard();
		var first = board.addPlayerTeam("first");
		compare(first, true);
		for (int i = 1; i < 512; i++) compare(board.addPlayerTeam("team" + i), true);
		var overflow = board.addPlayerTeam("overflow");
		compare(overflow, true);
		compare(overflow, true);
		assertEquals(514, encodes);
		compare(first, true);
		first.setPlayerPrefix(Component.literal("changed"));
		compare(first, true);
		compare(first, true);
		assertEquals(515, encodes);
	}

	@Test
	void neverSubstitutesBytesForANewCodecOrForAnUnrelatedBufferPrefix() {
		var packet = ClientboundSetPlayerTeamPacket.createAddOrModifyPacket(new Scoreboard().addPlayerTeam("a"), true);
		ByteBuf output = Unpooled.buffer();
		try {
			replay.encode(encoder, output, packet);
			StreamEncoder<ByteBuf, ClientboundSetPlayerTeamPacket> other = (buffer, ignored) -> buffer.writeByte(42);
			replay.encode(other, output.clear(), packet);
			assertEquals(42, output.readUnsignedByte());
			replay.encode(encoder, output.clear().writeByte(9), packet);
			assertEquals(9, output.readUnsignedByte());
			assertTrue(output.isReadable());
			assertEquals(2, encodes);
		} finally {
			output.release();
		}
	}
}
