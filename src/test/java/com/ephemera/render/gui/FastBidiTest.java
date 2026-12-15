package com.ephemera.render.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.resources.language.FormattedBidiReorder;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import org.junit.jupiter.api.Test;

class FastBidiTest {
	private record EmittedChar(int codePoint, Style style) {}

	private static List<EmittedChar> collect(FormattedCharSequence seq) {
		List<EmittedChar> out = new ArrayList<>();
		seq.accept((index, style, codePoint) -> {
			out.add(new EmittedChar(codePoint, style));
			return true;
		});
		return out;
	}

	@Test
	void singleAndMultiRunParityWithVanillaReorder() {
		FormattedText[] samples = {
			Component.literal("Hello, Minemen Club! 1409 FPS"),
			Component.literal("\u00A7aKills: \u00A7f42 \u00A7lGG"),
			Component.literal("Rank: ").withStyle(ChatFormatting.GRAY)
				.append(Component.literal("[VIP+] ").withStyle(Style.EMPTY.withColor(ChatFormatting.GOLD).withBold(true)))
				.append(Component.literal("Player123").withStyle(ChatFormatting.WHITE)),
			Component.literal("Score ").withStyle(ChatFormatting.AQUA)
				.append(Component.literal("\u00A7c100\u00A7r pts")),
			Component.literal("a\uD83D\uDE00b")
		};
		for (FormattedText text : samples) {
			for (boolean defaultRtl : new boolean[] {false, true}) {
				FormattedCharSequence fast = FastBidi.tryReorder(text, defaultRtl);
				assertNotNull(fast, "Expected fast path for: " + text.getString());
				FormattedCharSequence vanilla = FormattedBidiReorder.reorder(text, defaultRtl);
				assertEquals(collect(vanilla), collect(fast), "Parity mismatch for: " + text.getString());
			}
		}
	}

	@Test
	void valueKeyedSequencesMatchFreshlyReorderedCopies() {
		FormattedCharSequence a1 = FastBidi.tryReorder(Component.literal("CPS: 12 | 0"), false);
		FormattedCharSequence a2 = FastBidi.tryReorder(Component.literal("CPS: 12 | 0"), false);
		FormattedCharSequence b = FastBidi.tryReorder(Component.literal("CPS: 13 | 0"), false);

		FastBidi.ValueKeyedSequence va1 = assertInstanceOf(FastBidi.ValueKeyedSequence.class, a1);
		FastBidi.ValueKeyedSequence va2 = assertInstanceOf(FastBidi.ValueKeyedSequence.class, a2);
		FastBidi.ValueKeyedSequence vb = assertInstanceOf(FastBidi.ValueKeyedSequence.class, b);

		assertEquals(va1.valueHash(), va2.valueHash());
		assertTrue(va1.sameContent(va2));
		assertFalse(va1.sameContent(vb));

		Component multi1 = Component.literal("Ping: ").withStyle(ChatFormatting.GRAY)
			.append(Component.literal("24ms").withStyle(ChatFormatting.GREEN));
		Component multi2 = Component.literal("Ping: ").withStyle(ChatFormatting.GRAY)
			.append(Component.literal("24ms").withStyle(ChatFormatting.GREEN));
		Component multiDiffStyle = Component.literal("Ping: ").withStyle(ChatFormatting.GRAY)
			.append(Component.literal("24ms").withStyle(ChatFormatting.RED));

		FastBidi.ValueKeyedSequence vm1 = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(multi1, false));
		FastBidi.ValueKeyedSequence vm2 = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(multi2, false));
		FastBidi.ValueKeyedSequence vmDiff = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(multiDiffStyle, false));

		assertEquals(vm1.valueHash(), vm2.valueHash());
		assertTrue(vm1.sameContent(vm2));
		assertFalse(vm1.sameContent(vmDiff));
		assertNotEquals(vm1.valueHash(), vmDiff.valueHash());
		assertFalse(va1.sameContent(vm1));
	}

	@Test
	void emptyAndFallbackCasesBehaveSafely() {
		assertSame(FormattedCharSequence.EMPTY, FastBidi.tryReorder(Component.empty(), false));
		assertSame(FormattedCharSequence.EMPTY, FastBidi.tryReorder(Component.empty(), true));
		// RTL & bidi controls fall back to vanilla
		assertNull(FastBidi.tryReorder(Component.literal("abc \u05D0\u05D1"), false));
		assertNull(FastBidi.tryReorder(Component.literal("a\u202Eb"), false));
		// Trailing lone § falls back to vanilla
		assertNull(FastBidi.tryReorder(Component.literal("abc\u00A7"), false));
		// Default-RTL with only legacy color code + digits has no strong LTR once §a is stripped
		assertNull(FastBidi.tryReorder(Component.literal("\u00A7a123"), true));
		// Default-LTR with legacy color code + digits is accepted and matches vanilla
		FormattedCharSequence digits = FastBidi.tryReorder(Component.literal("\u00A7a123"), false);
		assertNotNull(digits);
		assertEquals(collect(FormattedBidiReorder.reorder(Component.literal("\u00A7a123"), false)), collect(digits));
	}

	@Test
	void interactiveEventsPreventCacheAliasingForIdenticalVisibleText() {
		Component acceptA = Component.literal("[Accept]").withStyle(
			Style.EMPTY.withColor(ChatFormatting.GREEN)
				.withClickEvent(new ClickEvent.RunCommand("/party accept Alice")));
		Component acceptB = Component.literal("[Accept]").withStyle(
			Style.EMPTY.withColor(ChatFormatting.GREEN)
				.withClickEvent(new ClickEvent.RunCommand("/party accept Bob")));
		Component acceptPlain = Component.literal("[Accept]").withStyle(
			Style.EMPTY.withColor(ChatFormatting.GREEN));
		Component acceptA2 = Component.literal("[Accept]").withStyle(
			Style.EMPTY.withColor(ChatFormatting.GREEN)
				.withClickEvent(new ClickEvent.RunCommand("/party accept Alice")));

		FastBidi.ValueKeyedSequence va = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(acceptA, false));
		FastBidi.ValueKeyedSequence vb = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(acceptB, false));
		FastBidi.ValueKeyedSequence vp = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(acceptPlain, false));
		FastBidi.ValueKeyedSequence va2 = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(acceptA2, false));

		assertFalse(va.sameContent(vb), "Distinct ClickEvents must never alias");
		assertFalse(va.sameContent(vp), "Clickable and plain text must never alias");
		assertTrue(va.sameContent(va2));
		assertEquals(va.valueHash(), va2.valueHash());

		Component hoverA = Component.literal("Player").withStyle(
			Style.EMPTY.withHoverEvent(new HoverEvent.ShowText(Component.literal("Rank: MVP"))));
		Component hoverB = Component.literal("Player").withStyle(
			Style.EMPTY.withHoverEvent(new HoverEvent.ShowText(Component.literal("Rank: VIP"))));
		FastBidi.ValueKeyedSequence vhA = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(hoverA, false));
		FastBidi.ValueKeyedSequence vhB = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(hoverB, false));
		assertFalse(vhA.sameContent(vhB), "Distinct HoverEvents must never alias");

		Component insA = Component.literal("Name").withStyle(Style.EMPTY.withInsertion("Alice"));
		Component insB = Component.literal("Name").withStyle(Style.EMPTY.withInsertion("Bob"));
		FastBidi.ValueKeyedSequence viA = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(insA, false));
		FastBidi.ValueKeyedSequence viB = assertInstanceOf(FastBidi.ValueKeyedSequence.class, FastBidi.tryReorder(insB, false));
		assertFalse(viA.sameContent(viB), "Distinct Insertions must never alias");
	}

	@Test
	void decorationRunStartIndicesMatchVanillaSubStringSource() {
		FormattedText[] samples = {
			// Same-style siblings (underlined): only the very first glyph may receive index == 0.
			Component.literal("Click ").withStyle(Style.EMPTY.withUnderlined(true))
				.append(Component.literal("here").withStyle(Style.EMPTY.withUnderlined(true)))
				.append(Component.literal(" now").withStyle(Style.EMPTY.withUnderlined(true))),
			// Leading legacy §n must emit index == 0 on 'H' (not raw offset 2).
			Component.literal("\u00A7nHello"),
			// Multi-run with legacy §n followed by same-style continuation and then style change.
			Component.literal("\u00A7nHello ").append(Component.literal("\u00A7nWorld")).append(Component.literal("\u00A7c!"))
		};
		for (FormattedText text : samples) {
			FormattedCharSequence vanilla = FormattedBidiReorder.reorder(text, false);
			FormattedCharSequence fast = FastBidi.tryReorder(text, false);
			assertNotNull(fast);
			List<Boolean> vanillaZeroFlags = new ArrayList<>();
			vanilla.accept((idx, style, cp) -> {
				vanillaZeroFlags.add(idx == 0);
				return true;
			});
			List<Boolean> fastZeroFlags = new ArrayList<>();
			fast.accept((idx, style, cp) -> {
				fastZeroFlags.add(idx == 0);
				return true;
			});
			assertEquals(vanillaZeroFlags, fastZeroFlags, "index==0 decoration boundary mismatch for: " + text.getString());
		}
	}
}
