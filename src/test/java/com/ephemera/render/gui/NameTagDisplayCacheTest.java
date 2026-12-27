package com.ephemera.render.gui;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.ChatFormatting;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class NameTagDisplayCacheTest {
	@AfterEach
	void tearDown() {
		NameTagDisplayCache.invalidateWidths();
	}

	@Test
	void staticComponentValidatorAcceptsSafeTreesAndRejectsDynamicOrObfuscatedTrees() {
		assertTrue(NameTagDisplayCache.isSafeStaticComponent(null));
		assertTrue(NameTagDisplayCache.isSafeStaticComponent(Component.empty()));
		assertTrue(NameTagDisplayCache.isSafeStaticComponent(Component.literal("[RED] Fighter_01").withStyle(ChatFormatting.RED)));
		assertTrue(NameTagDisplayCache.isSafeStaticComponent(Component.translatable("entity.minecraft.player", "Alex", 42)));

		// Obfuscated text changes glyphs every frame and must be rejected.
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(
			Component.literal("secret").withStyle(s -> s.withObfuscated(true))));
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(
			Component.literal("prefix ").append(Component.literal("x").withStyle(s -> s.withObfuscated(true)))));

		// Dynamic contents (keybind, score, selector) must be rejected.
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(Component.keybind("key.jump")));
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(
			Component.literal("[VIP] ").append(Component.keybind("key.sneak"))));
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(Component.score("Steve", "kills")));

		// Deeply nested or huge trees must be bounded and rejected safely.
		MutableComponent deep = Component.literal("root");
		MutableComponent cur = deep;
		for (int i = 0; i < 12; i++) {
			MutableComponent next = Component.literal("n" + i);
			cur.append(next);
			cur = next;
		}
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(deep), "excessive depth must be rejected");

		MutableComponent wide = Component.literal("wide");
		for (int i = 0; i < 40; i++) {
			wide.append(Component.literal("s" + i));
		}
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(wide), "excessive node count must be rejected");
	}

	@Test
	void widthCacheRejectsEveryInPlaceComponentMutation() {
		Language lang = Language.getInstance();
		long gen = 7L;

		// 1. Root bold style mutation must invalidate cached width immediately.
		MutableComponent rootStyled = Component.literal("Fighter_01").withStyle(ChatFormatting.RED);
		assertTrue(NameTagDisplayCache.storeWidthInternal(null, rootStyled, 62, lang, gen));
		assertEquals(62, NameTagDisplayCache.lookupWidthInternal(null, rootStyled, lang, gen));
		rootStyled.withStyle(ChatFormatting.BOLD);
		assertEquals(-1, NameTagDisplayCache.lookupWidthInternal(null, rootStyled, lang, gen),
			"Root bold mutation must miss width cache");

		// 2. Appended sibling must invalidate cached width immediately.
		MutableComponent appended = Component.literal("[VIP] ").append(Component.literal("Player_1"));
		assertTrue(NameTagDisplayCache.storeWidthInternal(null, appended, 88, lang, gen));
		assertEquals(88, NameTagDisplayCache.lookupWidthInternal(null, appended, lang, gen));
		appended.append(Component.literal(" [20 HP]"));
		assertEquals(-1, NameTagDisplayCache.lookupWidthInternal(null, appended, lang, gen),
			"Sibling append must miss width cache");

		// 3. Same-size sibling replacement must invalidate cached width immediately.
		MutableComponent replaced = Component.empty().append(Component.literal("A")).append(Component.literal("B"));
		assertTrue(NameTagDisplayCache.storeWidthInternal(null, replaced, 14, lang, gen));
		assertEquals(14, NameTagDisplayCache.lookupWidthInternal(null, replaced, lang, gen));
		replaced.getSiblings().set(1, Component.literal("WWWWWWWW"));
		assertEquals(-1, NameTagDisplayCache.lookupWidthInternal(null, replaced, lang, gen),
			"Same-size sibling replacement must miss width cache");

		// 4. Nested child style mutation must invalidate cached width immediately.
		MutableComponent nestedChild = Component.literal("Nested");
		MutableComponent nestedRoot = Component.literal("Outer ").append(Component.literal("Mid ").append(nestedChild));
		assertTrue(NameTagDisplayCache.storeWidthInternal(null, nestedRoot, 95, lang, gen));
		assertEquals(95, NameTagDisplayCache.lookupWidthInternal(null, nestedRoot, lang, gen));
		nestedChild.withStyle(ChatFormatting.BOLD);
		assertEquals(-1, NameTagDisplayCache.lookupWidthInternal(null, nestedRoot, lang, gen),
			"Nested child style mutation must miss width cache");

		// 5. Translatable arg array mutation must invalidate cached width immediately.
		MutableComponent tr = Component.translatable("entity.minecraft.player", "Alex", 10);
		assertTrue(NameTagDisplayCache.storeWidthInternal(null, tr, 50, lang, gen));
		assertEquals(50, NameTagDisplayCache.lookupWidthInternal(null, tr, lang, gen));
		((TranslatableContents) tr.getContents()).getArgs()[0] = "MuchLongerName";
		assertEquals(-1, NameTagDisplayCache.lookupWidthInternal(null, tr, lang, gen),
			"Translatable arg array mutation must miss width cache");

		// 6. Generation change and explicit invalidateWidths() must miss.
		MutableComponent stable = Component.literal("StableName");
		assertTrue(NameTagDisplayCache.storeWidthInternal(null, stable, 60, lang, gen));
		assertEquals(-1, NameTagDisplayCache.lookupWidthInternal(null, stable, lang, gen + 1L));
		assertEquals(60, NameTagDisplayCache.lookupWidthInternal(null, stable, lang, gen));
		NameTagDisplayCache.invalidateWidths();
		assertEquals(-1, NameTagDisplayCache.lookupWidthInternal(null, stable, lang, gen));
	}

	@Test
	void mutableNumberArgsAreRejectedWhileImmutableValueTypesAreAccepted() {
		Language lang = Language.getInstance();
		long gen = 11L;

		// Immutable value arguments must be accepted.
		assertTrue(NameTagDisplayCache.isSafeStaticComponent(
			Component.translatable("test.key", "Alice", 42, 3.5d, true, 'Z',
				java.math.BigInteger.TEN, java.math.BigDecimal.ONE)));

		// Mutable Number subclasses (e.g. AtomicInteger, AtomicLong, custom subclasses) can mutate
		// their formatted text without changing object identity and MUST be rejected.
		var atomicInt = new java.util.concurrent.atomic.AtomicInteger(10);
		MutableComponent withAtomicInt = Component.translatable("test.hp", atomicInt);
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(withAtomicInt),
			"AtomicInteger arg must be rejected as mutable");
		assertFalse(NameTagDisplayCache.storeWidthInternal(null, withAtomicInt, 40, lang, gen),
			"Width cache must refuse mutable AtomicInteger arg");

		var atomicLong = new java.util.concurrent.atomic.AtomicLong(99L);
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(Component.translatable("test.score", atomicLong)),
			"AtomicLong arg must be rejected as mutable");

		Number mutableBigDecimalSubclass = new java.math.BigDecimal("1.0") {
			private static final long serialVersionUID = 1L;
		};
		assertFalse(NameTagDisplayCache.isSafeStaticComponent(
			Component.translatable("test.sub", mutableBigDecimalSubclass)),
			"BigDecimal subclass must be rejected");
	}
}
