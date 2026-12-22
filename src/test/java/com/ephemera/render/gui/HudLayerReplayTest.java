package com.ephemera.render.gui;

import com.ephemera.core.gui.HudReplayPolicy;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import org.joml.Matrix3x2f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HudLayerReplayTest {
	private static final Matrix3x2f POSE = new Matrix3x2f();
	private static final Object OWNER = new Object();

	private final HudLayerReplay replay = new HudLayerReplay();
	private long now = 1_000;

	/** The accessors GuiRenderStateMixin adds in game. */
	private static final class State extends GuiRenderState implements GuiRenderStateAccess {
		private static Field field(String name) {
			try {
				Field field = GuiRenderState.class.getDeclaredField(name);
				field.setAccessible(true);
				return field;
			} catch (ReflectiveOperationException e) {
				throw new AssertionError(e);
			}
		}

		private Object read(String name) {
			try {
				return field(name).get(this);
			} catch (IllegalAccessException e) {
				throw new AssertionError(e);
			}
		}

		@Override public List<?> ephemera$strata() { return (List<?>) read("strata"); }
		@Override public int ephemera$firstStratumAfterBlur() { return (int) read("firstStratumAfterBlur"); }
		@Override public Object ephemera$current() { return read("current"); }
		@Override public ScreenRectangle ephemera$lastElementBounds() { return (ScreenRectangle) read("lastElementBounds"); }

		@Override
		public void ephemera$resume(Object node, ScreenRectangle lastBounds) {
			try {
				field("current").set(this, node);
				field("lastElementBounds").set(this, lastBounds);
			} catch (IllegalAccessException e) {
				throw new AssertionError(e);
			}
		}

		/** Every node of the last stratum with the elements it holds, then the insertion point. */
		List<Object> layout() {
			List<Object> out = new ArrayList<>();
			int depth = 0;
			for (var node = (GuiRenderState.Node) ephemera$strata().getLast(); node != null; node = node.up, depth++) {
				out.add(node.elementStates == null ? List.of() : List.copyOf(node.elementStates));
				if (node == ephemera$current()) out.add(depth);
			}
			out.add(String.valueOf(ephemera$lastElementBounds()));
			return out;
		}
	}

	private static GuiElementRenderState element(int x, int y, int width, int height) {
		return new ColoredRectangleRenderState(null, null, POSE, x, y, x + width, y + height, -1, -1, null);
	}

	/** Another mod's type. Proxied because the methods other than bounds differ between Minecraft versions. */
	private static GuiElementRenderState foreign(int x, int y, int width, int height) {
		var bounds = new ScreenRectangle(x, y, width, height);
		return (GuiElementRenderState) Proxy.newProxyInstance(HudLayerReplayTest.class.getClassLoader(),
			new Class<?>[]{GuiElementRenderState.class}, (self, method, args) -> switch (method.getName()) {
				case "bounds" -> bounds;
				case "equals" -> self == args[0];
				case "hashCode" -> System.identityHashCode(self);
				case "toString" -> bounds.toString();
				default -> throw new AssertionError(method);
			});
	}

	private final GuiElementRenderState background = element(0, 0, 50, 50);
	private final GuiElementRenderState line = element(5, 5, 10, 10);
	private final GuiElementRenderState overlapping = element(8, 8, 10, 10);
	private final GuiElementRenderState apart = element(80, 80, 5, 5);

	private boolean frame(State state, long tick, GuiElementRenderState... layer) {
		now += 1_000;
		state.nextStratum();
		if (replay.replay(state, OWNER, 320, 240, POSE, now, tick)) return true;
		for (var element : layer) state.addGuiElement(element);
		replay.record(state);
		return false;
	}

	@Test
	void replayRebuildsTheSameNodesAndInsertionPoint() {
		var extracted = new State();
		assertFalse(frame(extracted, 0, background, line, overlapping, apart));
		var replayed = new State();
		replayed.addGuiElement(apart);
		assertTrue(frame(replayed, 0));
		assertEquals(extracted.layout(), replayed.layout());

		// Whatever another mod adds next has to land in the same place too.
		var next = element(9, 9, 2, 2);
		extracted.addGuiElement(next);
		replayed.addGuiElement(next);
		assertEquals(extracted.layout(), replayed.layout());
	}

	@Test
	void emptyLayerReplaysAsEmpty() {
		var extracted = new State();
		assertFalse(frame(extracted, 0));
		var replayed = new State();
		assertTrue(frame(replayed, 0));
		assertEquals(extracted.layout(), replayed.layout());
	}

	@Test
	void emptyLayerKeepsTheBoundsOfWhateverCameBefore() {
		var recorded = new State();
		recorded.addGuiElement(background);
		assertFalse(frame(recorded, 0));
		var extracted = new State();
		extracted.addGuiElement(apart);
		extracted.nextStratum();
		var replayed = new State();
		replayed.addGuiElement(apart);
		assertTrue(frame(replayed, 0));
		extracted.addGuiElement(line);
		replayed.addGuiElement(line);
		assertEquals(extracted.layout(), replayed.layout());
	}

	@Test
	void slowFramesNeverReplay() {
		for (int i = 0; i < 5; i++) {
			assertFalse(frame(new State(), 0, line));
			now += HudReplayPolicy.REFRESH_NS;
		}
	}

	@Test
	void textIsComparedByContent() {
		var red = Style.EMPTY.withColor(0xFF0000);
		assertTrue(HudLayerReplay.sameContent(text("abc", red), text("abc", red)));
		assertFalse(HudLayerReplay.sameContent(text("abc", red), text("abd", red)));
		assertFalse(HudLayerReplay.sameContent(text("abc", red), text("abc", Style.EMPTY)));
		assertFalse(HudLayerReplay.sameContent(text("abc", red), text("ab", red)));
		assertFalse(HudLayerReplay.sameContent(text("ab", red), text("abc", red)));
	}

	/** A new instance each time, as vanilla reordering returns for right-to-left text. */
	private static FormattedCharSequence text(String value, Style style) {
		return sink -> {
			for (int i = 0; i < value.length(); i++) if (!sink.accept(i, style, value.charAt(i))) return false;
			return true;
		};
	}

	@Test
	void anotherModsElementsAreNeverHeld() {
		for (int i = 0; i < 5; i++) assertFalse(frame(new State(), 0, line, foreign(0, 0, 5, 5)));
	}

	@Test
	void newTickAgeOwnerSizeAndTexturesForceAnExtraction() {
		assertFalse(frame(new State(), 0, line));
		assertTrue(frame(new State(), 0));
		assertFalse(frame(new State(), 1, line));
		assertTrue(frame(new State(), 1));
		now += HudReplayPolicy.REFRESH_NS;
		assertFalse(frame(new State(), 1, line));
		GuiRetainedFrameInvalidator.bump();
		assertFalse(frame(new State(), 1, line));
		assertTrue(frame(new State(), 1));

		assertFalse(replay.replay(new State(), new Object(), 320, 240, POSE, now, 1));
		assertFalse(replay.replay(new State(), OWNER, 321, 240, POSE, now, 1));
		assertFalse(replay.replay(new State(), OWNER, 320, 240, new Matrix3x2f().translate(1, 0), now, 1));
	}

	@Test
	void usedOrSplitStrataAreNeverReplayed() {
		assertFalse(frame(new State(), 0, line));
		var used = new State();
		used.addGuiElement(apart);
		assertFalse(replay.replay(used, OWNER, 320, 240, POSE, now, 0));

		var split = new State();
		now += HudReplayPolicy.REFRESH_NS;
		assertFalse(replay.replay(split, OWNER, 320, 240, POSE, now, 0));
		split.addGuiElement(line);
		split.nextStratum();
		replay.record(split);
		assertFalse(frame(new State(), 0, line));
	}

	@Test
	void layerAnimatedByAnotherModAlmostNeverReplays() {
		int replayed = 0;
		for (int i = 0; i < 20_000; i++) {
			if (frame(new State(), 0, element(i, 0, 5, 5))) replayed++;
			now += 1_000_000;
		}
		assertTrue(replayed < 100, replayed + " of 20000 frames");
	}

	@Test
	void secondaryKeyAndExtraKeyChangesInvalidateReplay() {
		Object modeA = new Object();
		Object modeB = new Object();
		var s1 = new State();
		s1.nextStratum();
		now += 1_000;
		assertFalse(replay.replay(s1, OWNER, modeA, 10, 320, 240, POSE, now, 0));
		s1.addGuiElement(line);
		replay.record(s1);

		var s2 = new State();
		s2.nextStratum();
		now += 1_000;
		assertTrue(replay.replay(s2, OWNER, modeA, 10, 320, 240, POSE, now, 0));

		var s3 = new State();
		s3.nextStratum();
		now += 1_000;
		assertFalse(replay.replay(s3, OWNER, modeB, 10, 320, 240, POSE, now, 0));
		s3.addGuiElement(line);
		replay.record(s3);

		var s4 = new State();
		s4.nextStratum();
		now += 1_000;
		assertFalse(replay.replay(s4, OWNER, modeB, 11, 320, 240, POSE, now, 0));
		replay.abort();
	}

}
