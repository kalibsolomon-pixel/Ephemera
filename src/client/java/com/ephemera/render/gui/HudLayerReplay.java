package com.ephemera.render.gui;

import com.ephemera.core.gui.HudReplayPolicy;
import com.ephemera.mixin.client.gui.GuiTextRenderStateAccess;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.client.renderer.state.gui.TiledBlitRenderState;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;

/**
 * Records what one HUD layer adds to its own stratum and adds the same render states again on the
 * following frames, in place of formatting, measuring and layering every line at the frame rate.
 * <p>
 * Vanilla opens a new stratum right before the sidebar, chat and tab list, so the recorded node
 * chain cannot depend on anything drawn earlier. A layer that is not alone in a fresh stratum, or
 * that adds items, pictures, per-frame text or another mod's own element type, is never replayed. {@link HudReplayPolicy} limits
 * the age of a recording and stops replaying layers that another mod animates.
 * <p>
 * Render thread only.
 */
public final class HudLayerReplay {
	public static final HudLayerReplay SIDEBAR = new HudLayerReplay();
	public static final HudLayerReplay CHAT = new HudLayerReplay();
	public static final HudLayerReplay TAB_LIST = new HudLayerReplay();

	/** Moves up one node. Everything else in a recording is an element or a text state. */
	private static final Object UP = new Object();
	private static final int MAX_STATES = 4096;
	/** Vanilla's states are immutable. Another mod may recycle its own as soon as the frame ends. */
	private static final ClassValue<Boolean> REUSABLE = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			return type == GuiTextRenderState.class || type == ColoredRectangleRenderState.class
				|| type == BlitRenderState.class || type == TiledBlitRenderState.class;
		}
	};

	private final HudReplayPolicy policy = new HudReplayPolicy();
	private Object[] states = new Object[64];
	private Object[] previous = new Object[64];
	private int size;
	private int currentDepth;
	/** An empty layer leaves the bounds of whatever was drawn before it alone. */
	private boolean empty;
	private boolean textured;
	private ScreenRectangle lastBounds;

	// Everything outside the layer that its output depends on, compared before each replay.
	private final Matrix3x2f pose = new Matrix3x2f();
	private Object owner;
	private Object secondaryKey;
	private int extraKey;
	private int width;
	private int height;
	private long epoch;

	private boolean recording;
	private GuiRenderState.Node root;
	private int strata;
	private int blur;
	private long startNs;
	private long startTick;

	HudLayerReplay() {}

	/** Drops retained text, textures and world objects on world change and resource reload. */
	public static void clearAll() {
		SIDEBAR.clear();
		CHAT.clear();
		TAB_LIST.clear();
	}

	private void clear() {
		policy.reset();
		recording = false;
		root = null;
		owner = null;
		secondaryKey = null;
		extraKey = 0;
		lastBounds = null;
		size = 0;
		Arrays.fill(states, null);
		Arrays.fill(previous, null);
	}

	/** Cancels an active recording (e.g. if extraction threw) without pinning the node graph. */
	public void abort() {
		recording = false;
		root = null;
	}

	/** Discards any cached recording so the next eligible frame re-extracts freshly. */
	public void invalidate() {
		abort();
		policy.discard();
	}

	/**
	 * Adds the recorded layer and returns true, or returns false when the caller has to extract it.
	 * After an extraction the caller passes the same graphics to {@link #record}.
	 */
	public boolean replay(GuiGraphicsExtractor graphics, Object owner) {
		return replay(graphics, owner, null, 0);
	}

	/** Overload keyed on an additional object and integer state (e.g. chat mode/tick or tab objective/width). */
	public boolean replay(GuiGraphicsExtractor graphics, Object owner, Object secondary, int extra) {
		recording = false;
		return GuiFeatures.get().hudLayerReplay && graphics.scissorStack.peek() == null
			&& replay(graphics.guiRenderState, owner, secondary, extra, graphics.guiWidth(), graphics.guiHeight(),
				graphics.pose(), System.nanoTime(), GuiItemBakingManager.textureTicks());
	}

	/** Reads back what the layer added since {@link #replay} returned false. */
	public void record(GuiGraphicsExtractor graphics) {
		record(graphics.guiRenderState);
	}

	boolean replay(GuiRenderState target, Object owner, int width, int height, Matrix3x2fc pose, long now, long tick) {
		return replay(target, owner, null, 0, width, height, pose, now, tick);
	}

	boolean replay(GuiRenderState target, Object owner, Object secondary, int extra, int width, int height,
			Matrix3x2fc pose, long now, long tick) {
		recording = false;
		if (this.owner != owner) {
			policy.reset();
		}
		if (!policy.worthRecording(now) || !(target instanceof GuiRenderStateAccess state) || policy.paused(now)
				|| !(state.ephemera$current() instanceof GuiRenderState.Node node) || !isFresh(node)) {
			return false;
		}
		long epoch = GuiRetainedFrameInvalidator.epoch();
		if (this.owner != owner || this.secondaryKey != secondary || this.extraKey != extra
				|| this.width != width || this.height != height
				|| this.epoch != epoch || !this.pose.equals(pose)) {
			policy.discard();
			this.owner = owner;
			this.secondaryKey = secondary;
			this.extraKey = extra;
			this.width = width;
			this.height = height;
			this.epoch = epoch;
			this.pose.set(pose);
		} else if (policy.mayReplay(now, tick)) {
			if (texturesOpen()) {
				add(target, state, node);
				return true;
			}
			policy.discard();
		}
		root = node;
		strata = state.ephemera$strata().size();
		blur = state.ephemera$firstStratumAfterBlur();
		startNs = now;
		startTick = tick;
		recording = true;
		return false;
	}

	void record(GuiRenderState target) {
		if (!recording) {
			return;
		}
		recording = false;
		GuiRenderState.Node node = root;
		root = null;
		GuiRenderStateAccess state = (GuiRenderStateAccess) target;
		// A temporary glyph is replaced as soon as its real one is ready. Texture changes end up in the epoch.
		if (state.ephemera$strata().size() != strata || WorldPreparedTextCache.isDeferred()
				|| GuiRetainedFrameInvalidator.epoch() != epoch) {
			policy.discard();
			return;
		}
		Object[] old = states;
		int oldSize = size;
		states = previous;
		previous = old;
		if (state.ephemera$firstStratumAfterBlur() != blur || !collect(node, state.ephemera$current())) {
			policy.pause(startNs);
			forget();
			return;
		}
		lastBounds = state.ephemera$lastElementBounds();
		policy.recorded(startNs, startTick, sameStates(old, oldSize, states, size));
		if (policy.paused(startNs)) {
			forget();
		} else {
			Arrays.fill(previous, 0, oldSize, null);
		}
	}

	private void forget() {
		size = 0;
		Arrays.fill(states, null);
		Arrays.fill(previous, null);
	}

	/** Mods may close a texture they own without going through the texture manager. */
	private boolean texturesOpen() {
		if (textured) {
			for (int i = 0, n = size; i < n; i++) {
				TextureSetup setup = states[i] instanceof BlitRenderState blit ? blit.textureSetup()
					: states[i] instanceof TiledBlitRenderState tiled ? tiled.textureSetup() : null;
				if (setup == null) {
					continue;
				}
				// The view type moved to another package in 26.3, so it stays unnamed here.
				var first = setup.texure0();
				var second = setup.texure1();
				var third = setup.texure2();
				if (first != null && (first.isClosed() || first.texture().isClosed())
						|| second != null && (second.isClosed() || second.texture().isClosed())
						|| third != null && (third.isClosed() || third.texture().isClosed())) {
					return false;
				}
			}
		}
		return true;
	}

	private void add(GuiRenderState target, GuiRenderStateAccess state, GuiRenderState.Node node) {
		Object[] states = this.states;
		GuiRenderState.Node current = node;
		int depth = 0;
		for (int i = 0, n = size; i < n; i++) {
			Object next = states[i];
			if (next == UP) {
				target.up();
				node = (GuiRenderState.Node) state.ephemera$current();
				if (++depth == currentDepth) current = node;
			} else if (next instanceof GuiTextRenderState text) {
				node.addText(text);
			} else {
				node.addGuiElement((GuiElementRenderState) next);
			}
		}
		state.ephemera$resume(current, empty ? state.ephemera$lastElementBounds() : lastBounds);
	}

	/** The stratum is new when its only node is the root and nothing has been added to it. */
	private static boolean isFresh(GuiRenderState.Node node) {
		return node.parent == null && node.up == null && node.elementStates == null && node.textStates == null
			&& node.itemStates == null && node.picturesInPictureStates == null && node.glyphStates == null;
	}

	private boolean collect(GuiRenderState.Node node, Object current) {
		size = 0;
		currentDepth = 0;
		empty = true;
		textured = false;
		int depth = 0;
		boolean found = false;
		while (true) {
			if (node.itemStates != null || node.picturesInPictureStates != null || node.glyphStates != null) {
				return false;
			}
			if (node == current) {
				currentDepth = depth;
				found = true;
			}
			if (!append(node.elementStates) || !append(node.textStates)) {
				return false;
			}
			node = node.up;
			if (node == null) {
				return found;
			}
			depth++;
			put(UP);
		}
	}

	private boolean append(List<?> list) {
		if (list == null) {
			return true;
		}
		if (size + list.size() > MAX_STATES) {
			return false;
		}
		for (int i = 0, n = list.size(); i < n; i++) {
			Object next = list.get(i);
			if (!REUSABLE.get(next.getClass())) {
				return false;
			}
			empty = false;
			textured |= next instanceof BlitRenderState || next instanceof TiledBlitRenderState;
			if (next instanceof GuiTextRenderState text) {
				// Obfuscated text picks new glyphs on every preparation.
				Font.PreparedText prepared = ((GuiTextRenderStateAccess) (Object) text).ephemera$preparedText();
				if (!(prepared instanceof PreparedTextCacheable cacheable) || !cacheable.ephemera$isCacheable()) {
					return false;
				}
			}
			put(next);
		}
		return true;
	}

	private void put(Object next) {
		if (size == states.length) {
			states = Arrays.copyOf(states, size * 2);
		}
		states[size++] = next;
	}

	static boolean sameStates(Object[] a, int aSize, Object[] b, int bSize) {
		if (aSize != bSize) {
			return false;
		}
		for (int i = 0; i < aSize; i++) {
			Object x = a[i];
			Object y = b[i];
			if (x == y) {
				continue;
			}
			if (x instanceof GuiTextRenderState s && y instanceof GuiTextRenderState t ? !sameText(s, t) : !x.equals(y)) {
				return false;
			}
		}
		return true;
	}

	private static boolean sameText(GuiTextRenderState a, GuiTextRenderState b) {
		GuiTextRenderStateAccess x = (GuiTextRenderStateAccess) (Object) a;
		GuiTextRenderStateAccess y = (GuiTextRenderStateAccess) (Object) b;
		return x.ephemera$x() == y.ephemera$x() && x.ephemera$y() == y.ephemera$y()
			&& x.ephemera$color() == y.ephemera$color() && x.ephemera$backgroundColor() == y.ephemera$backgroundColor()
			&& x.ephemera$dropShadow() == y.ephemera$dropShadow()
			&& x.ephemera$includeEmpty() == y.ephemera$includeEmpty() && x.ephemera$font() == y.ephemera$font()
			&& a.pose.equals(b.pose) && Objects.equals(a.scissor, b.scissor)
			&& sameContent(x.ephemera$text(), y.ephemera$text());
	}

	/** Lines the left-to-right fast path cannot handle arrive as a new sequence every time. */
	static boolean sameContent(FormattedCharSequence a, FormattedCharSequence b) {
		if (WorldPreparedTextCache.matchesSequence(a, b)) {
			return true;
		}
		IntArrayList codePoints = new IntArrayList();
		List<Style> styles = new ArrayList<>();
		a.accept((index, style, codePoint) -> {
			codePoints.add(codePoint);
			styles.add(style);
			return true;
		});
		int[] matched = {0};
		return b.accept((index, style, codePoint) -> {
			int i = matched[0]++;
			return i < styles.size() && codePoints.getInt(i) == codePoint && styles.get(i).equals(style);
		}) && matched[0] == styles.size();
	}
}
