package com.ephemera.engine.client;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TickSpreaderTest {
	private static final long MS = 1_000_000L;
	private final Object level = new Object();
	private final List<String> ran = new ArrayList<>();
	private Object originalConfig;
	private long now;

	@BeforeEach
	void config() throws ReflectiveOperationException {
		var field = com.ephemera.EphemeraCommon.class.getDeclaredField("config");
		field.setAccessible(true);
		originalConfig = field.get(null);
		field.set(null, new com.ephemera.core.config.EphemeraConfig());
		TickSpreader.reset();
	}

	@AfterEach
	void restore() throws ReflectiveOperationException {
		TickSpreader.reset();
		var field = com.ephemera.EphemeraCommon.class.getDeclaredField("config");
		field.setAccessible(true);
		field.set(null, originalConfig);
	}

	/** A few plain frames, so the spreader knows how long a frame takes. */
	private void frames(long lengthNs) {
		now = 1L;
		TickSpreader.beforeTick(level);
		for (int i = 0; i < 4; i++) frame(lengthNs);
	}

	private void frame(long lengthNs) {
		TickSpreader.frame(now += lengthNs, level);
	}

	private void tick(String name) {
		TickSpreader.beforeTick(level);
		ran.add("entities" + name);
		TickSpreader.ambience(() -> ran.add("ambience" + name));
		TickSpreader.particles(() -> ran.add("particles" + name));
	}

	private void textures(String name) {
		TickSpreader.textures(() -> ran.add("textures" + name));
	}

	@Test
	void exhaustedBudgetDelaysOnlyTexturesByOneFastFrame() {
		frames(MS);
		textures("1");
		tick("1");
		frame(MS);
		frame(MS);
		TickSpreader.frame(now += MS, level, true);
		assertEquals(List.of("entities1", "ambience1", "particles1"), ran);
		TickSpreader.frame(now += MS, level, true);
		frame(MS);
		assertEquals(List.of("entities1", "ambience1", "particles1", "textures1"), ran);
	}

	@Test
	void extraTextureDelayCannotCrossTickOrSlowFrame() {
		frames(MS);
		textures("1");
		frame(MS);
		frame(MS);
		TickSpreader.frame(now += MS, level, true);
		assertTrue(ran.isEmpty());
		TickSpreader.beforeTick(level);
		assertEquals(List.of("textures1"), ran);
		textures("2");
		frame(MS);
		frame(MS);
		TickSpreader.frame(now += 5 * MS, level, true);
		assertEquals(List.of("textures1", "textures2"), ran);
	}

	@Test
	void fastFramesShareTheWork() {
		frames(MS);
		textures("1");
		tick("1");
		frame(2 * MS);
		assertEquals(List.of("entities1"), ran, "nothing cosmetic in the tick's own frame");
		assertEquals(1f, TickSpreader.particlePartial(0.1f), "held at the end of the last tick");
		frame(MS);
		assertEquals(List.of("entities1", "ambience1", "particles1"), ran);
		assertEquals(0.1f, TickSpreader.particlePartial(0.1f));
		assertTrue(TickSpreader.particlesSpread());
		frame(MS);
		assertEquals(List.of("entities1", "ambience1", "particles1", "textures1"), ran);
	}

	@Test
	void particlesStayInTheTickWhenHoldingThemWouldShow() {
		frames(7 * MS);
		textures("1");
		tick("1");
		assertEquals(List.of("entities1", "ambience1", "particles1"), ran);
		assertEquals(0.1f, TickSpreader.particlePartial(0.1f));
	}

	@Test
	void slowFramesRunEverythingInTheTick() {
		frames(20 * MS);
		textures("1");
		tick("1");
		assertEquals(List.of("textures1", "entities1", "ambience1", "particles1"), ran);
	}

	@Test
	void ticksInOneFrameKeepTheVanillaOrder() {
		frames(MS);
		textures("1");
		tick("1");
		tick("2");
		tick("3");
		frame(MS);
		frame(MS);
		assertEquals(List.of("entities1", "ambience1", "particles1", "entities2", "ambience2", "particles2",
			"entities3", "ambience3", "particles3"), ran);
	}

	@Test
	void anUnfinishedTickCompletesBeforeTheNext() {
		frames(MS);
		textures("1");
		tick("1");
		frame(MS);
		textures("2");
		tick("2");
		assertEquals(List.of("entities1", "textures1", "ambience1", "particles1", "entities2"), ran);
	}

	/** After a sudden slowdown every frame has a tick, so no plain frame corrects the estimate. */
	@Test
	void aTickInEveryFrameStopsSpreading() {
		frames(MS);
		tick("1");
		frame(60 * MS);
		tick("2");
		frame(60 * MS);
		// The slowdown shows after the second slow frame; what tick 2 left waiting still runs first.
		tick("3");
		assertEquals(List.of("ambience2", "particles2", "entities3", "ambience3", "particles3"),
			ran.subList(ran.size() - 5, ran.size()));
		assertEquals(0.1f, TickSpreader.particlePartial(0.1f));
	}

	@Test
	void aNewWorldDropsTheOldWorldsWork() {
		frames(MS);
		tick("1");
		ran.clear();
		TickSpreader.frame(now += MS, new Object());
		TickSpreader.beforeTick(level);
		assertEquals(List.of(), ran);
		assertEquals(0.1f, TickSpreader.particlePartial(0.1f));
	}

	/** The level can be replaced by a packet right before the next tick, with no frame in between. */
	@Test
	void aTickInANewWorldDropsTheOldWorldsWork() {
		frames(MS);
		tick("1");
		ran.clear();
		TickSpreader.beforeTick(new Object());
		assertEquals(List.of(), ran);
		TickSpreader.beforeTick(null);
		assertEquals(List.of(), ran);
	}

	@Test
	void aPauseFinishesTheTickFirst() {
		frames(MS);
		tick("1");
		TickSpreader.finish(level);
		assertEquals(List.of("entities1", "ambience1", "particles1"), ran);
	}

	@Test
	void particlesRunByTheNextTickBelongToItsFrame() {
		frames(MS);
		tick("1");
		TickSpreader.beforeTick(level);
		assertFalse(TickSpreader.particlesSpread());
	}

	@Test
	void aFailureLeavesNothingBehind() {
		frames(MS);
		TickSpreader.beforeTick(level);
		TickSpreader.ambience(() -> { throw new IllegalStateException(); });
		TickSpreader.particles(() -> ran.add("particles"));
		frame(MS);
		assertThrows(IllegalStateException.class, () -> frame(MS));
		frame(MS);
		assertEquals(List.of(), ran);
	}
}
