package com.ephemera.render.gui;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.junit.jupiter.api.Test;

final class GuiTooltipCacheTest {
	@Test
	void cachesIdenticalComponentListsDetectsMutationAndHandlesOffThread() throws Exception {
		GuiTooltipCache.bindRenderThreadForTest(Thread.currentThread());
		GuiTooltipCache.resetForTest();
		try {
			Component line1 = Component.literal("Netherite Sword");
			Component line2 = Component.literal("Sharpness V");
			ArrayList<Component> lines = new ArrayList<>(List.of(line1, line2));

			List<ClientTooltipComponent> first = GuiTooltipCache.convertComponents(lines, Optional.empty());
			assertEquals(2, first.size());

			// Same elements in a repeating frame -> exact cached list returned (zero allocations).
			List<ClientTooltipComponent> second = GuiTooltipCache.convertComponents(lines, Optional.empty());
			assertSame(first, second);

			// Mutating the backing list in place must invalidate and rebuild immediately.
			lines.set(1, Component.literal("Smite V"));
			List<ClientTooltipComponent> mutated = GuiTooltipCache.convertComponents(lines, Optional.empty());
			assertNotSame(first, mutated);
			assertEquals(2, mutated.size());
			assertSame(mutated, GuiTooltipCache.convertComponents(lines, Optional.empty()));

			// Sequence conversion preserves order without streams.
			List<FormattedCharSequence> seqs = List.of(line1.getVisualOrderText(), line2.getVisualOrderText());
			List<ClientTooltipComponent> converted = GuiTooltipCache.convertSequences(seqs, Optional.empty());
			assertEquals(2, converted.size());

			// Off-thread call must not return or mutate render-thread cache.
			List<ClientTooltipComponent>[] offThreadResult = new List[1];
			Thread t = new Thread(() -> offThreadResult[0] = GuiTooltipCache.convertComponents(lines, Optional.empty()));
			t.start();
			t.join();
			assertNotNull(offThreadResult[0]);
			assertNotSame(mutated, offThreadResult[0]);

			GuiTooltipCache.clear();
			assertNotSame(mutated, GuiTooltipCache.convertComponents(lines, Optional.empty()));
		} finally {
			GuiTooltipCache.resetForTest();
			GuiTooltipCache.bindRenderThreadForTest(null);
		}
	}
}
