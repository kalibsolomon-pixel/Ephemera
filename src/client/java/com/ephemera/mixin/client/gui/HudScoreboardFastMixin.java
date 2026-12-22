package com.ephemera.mixin.client.gui;

import com.ephemera.core.gui.SidebarTopEntries;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import net.minecraft.client.gui.Hud;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.Scoreboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** SidebarPipeline links this helper only for the intact vanilla pipeline, after HEAD cancellation. */
@Mixin(value = Hud.class, priority = 500)
abstract class HudScoreboardFastMixin {
	@Unique private final PlayerScoreEntry[] ephemera$sidebar = new PlayerScoreEntry[SidebarTopEntries.LIMIT];
	@Unique private boolean ephemera$selecting;

	@Unique
	private static Object[] ephemera$sidebarEntries(Collection<PlayerScoreEntry> scores,
			Predicate<PlayerScoreEntry> visible, Comparator<PlayerScoreEntry> order, Hud hud,
			Scoreboard board, NumberFormat format, MethodHandle mapper, IntFunction<Object[]> factory) throws Throwable {
		HudScoreboardFastMixin self = (HudScoreboardFastMixin) (Object) hud;
		if (scores.getClass() != ArrayList.class || self.ephemera$selecting) {
			// Foreign collections may override stream encounter order. Do not reuse live scratch.
			var selected = scores.stream().filter(visible).sorted(order).limit(SidebarTopEntries.LIMIT)
				.toArray(PlayerScoreEntry[]::new);
			return ephemera$formatSidebar(hud, board, format, mapper, factory, selected, selected.length);
		}
		self.ephemera$selecting = true;
		try {
			int count = SidebarTopEntries.select((List<PlayerScoreEntry>) scores, visible, order, self.ephemera$sidebar);
			return ephemera$formatSidebar(hud, board, format, mapper, factory, self.ephemera$sidebar, count);
		} finally {
			Arrays.fill(self.ephemera$sidebar, null);
			self.ephemera$selecting = false;
		}
	}

	@Unique
	private static Object[] ephemera$formatSidebar(Hud hud, Scoreboard board, NumberFormat format,
			MethodHandle mapper, IntFunction<Object[]> factory, PlayerScoreEntry[] entries, int count) throws Throwable {
		// Vanilla consumes the exact-length local-record array after this method returns.
		Object[] result = factory.apply(count);
		for (int i = 0; i < count; i++) result[i] = mapper.invoke(hud, board, format, entries[i]);
		return result;
	}
}
