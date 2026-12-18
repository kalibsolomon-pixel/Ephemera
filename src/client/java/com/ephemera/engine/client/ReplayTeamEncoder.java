package com.ephemera.engine.client;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.network.codec.StreamEncoder;
import net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket.Parameters;
import net.minecraft.world.scores.Team;
import net.minecraft.world.scores.TeamColor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Render-thread cache for the full team definitions Aurora Memory emits at every keyframe.
 * Only replay snapshots pass through here. The original codec supplies every stored byte,
 * including the packet id. Never retain a mutable component, a packet or a Netty buffer.
 */
public final class ReplayTeamEncoder {
	private static final int MAX_TEAMS = 512;
	private static final int MAX_PACKET_BYTES = 2048;
	private static final int MAX_LABEL_NODES = 24;
	private final Map<String, Entry> teams = new HashMap<>();
	private Object currentEncoder;
	private int remainingNodes;

	public void encode(StreamEncoder<? super ByteBuf, ? super ClientboundSetPlayerTeamPacket> encoder,
					   ByteBuf output, ClientboundSetPlayerTeamPacket packet) {
		if (encoder != currentEncoder) {
			teams.clear();
			currentEncoder = encoder;
		}
		Parameters p = packet.getParameters().orElse(null);
		if (output.writerIndex() != 0 || packet.getTeamAction() != ClientboundSetPlayerTeamPacket.Action.ADD
				|| p == null || packet.getPlayers().size() > 32) {
			encoder.encode(output, packet);
			return;
		}
		String name = packet.getName();
		Entry entry = teams.get(name);
		if (entry != null && entry.matches(packet, p)) {
			output.writeBytes(entry.bytes);
			return;
		}

		encoder.encode(output, packet);
		if (output.writerIndex() > MAX_PACKET_BYTES || output.readerIndex() != 0
				|| (entry == null && teams.size() >= MAX_TEAMS)) return;
		remainingNodes = MAX_LABEL_NODES;
		Label display = snapshot(p.displayName());
		Label prefix = snapshot(p.playerPrefix());
		Label suffix = snapshot(p.playerSuffix());
		if (display == null || prefix == null || suffix == null) return;
		byte[] bytes = new byte[output.writerIndex()];
		output.getBytes(0, bytes);
		teams.put(name, new Entry(List.copyOf(packet.getPlayers()), p.nameTagVisibility(), p.collisionRule(),
			p.color(), p.options(), display, prefix, suffix, bytes));
	}

	private record Entry(List<String> players, Team.Visibility visibility, Team.CollisionRule collision,
						 Optional<TeamColor> color, byte options, Label display, Label prefix, Label suffix, byte[] bytes) {
		boolean matches(ClientboundSetPlayerTeamPacket packet, Parameters p) {
			return options == p.options() && visibility == p.nameTagVisibility() && collision == p.collisionRule()
				&& color.equals(p.color()) && players.equals(packet.getPlayers()) && display.matches(p.displayName())
				&& prefix.matches(p.playerPrefix()) && suffix.matches(p.playerSuffix());
		}
	}

	// Text can mutate in place between snapshots. Compare the tree, including child order,
	// and use identity for the immutable literal and style so no wire detail is lost to equals().
	// Hover/click payloads can themselves refer to mutable objects.
	private Label snapshot(Component component) {
		if (--remainingNodes < 0 || component.getClass() != MutableComponent.class
				|| !(component.getContents() instanceof PlainTextContents text)
				|| (text != PlainTextContents.EMPTY && !(text instanceof PlainTextContents.LiteralContents))) return null;
		Style style = component.getStyle();
		List<Component> siblings = component.getSiblings();
		if (style.getHoverEvent() != null || style.getClickEvent() != null || siblings.size() > remainingNodes) return null;
		Label[] children = siblings.isEmpty() ? Label.EMPTY : new Label[siblings.size()];
		for (int i = 0; i < children.length; i++) {
			children[i] = snapshot(siblings.get(i));
			if (children[i] == null) return null;
		}
		return new Label(text, style, children);
	}

	private record Label(PlainTextContents contents, Style style, Label[] children) {
		private static final Label[] EMPTY = new Label[0];

		boolean matches(Component component) {
			if (component.getClass() != MutableComponent.class || contents != component.getContents()
					|| style != component.getStyle()) return false;
			List<Component> siblings = component.getSiblings();
			if (siblings.size() != children.length) return false;
			for (int i = 0; i < children.length; i++) {
				if (!children[i].matches(siblings.get(i))) return false;
			}
			return true;
		}
	}
}
