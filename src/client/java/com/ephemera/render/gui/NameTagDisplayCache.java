package com.ephemera.render.gui;

import com.ephemera.engine.common.EntityCustomNameCacheAccess;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.systems.RenderSystem;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentContents;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.scores.PlayerTeam;
import org.jspecify.annotations.Nullable;

/**
 * Render-thread display-name and nametag width caches for {@code EntityRenderer.getNameTag()} and
 * {@code SubmitNodeCollection.submitNameTag()}.
 *
 * <p>Validates every live input reference (team, scoreboard, prefix, suffix, team color, player
 * profile, custom name, language, font generation) AND verifies deep component-tree immutability
 * via zero-allocation {@link TreeSnapshot} checks on every lookup so in-place style/sibling/arg
 * mutations, team updates, custom-name packets, language reloads, and resource reloads can never
 * return stale display names or widths. Never caches globally on {@link Entity#getDisplayName()}
 * and stands down automatically whenever third-party behavior-changing mixins hook participating
 * classes.
 */
public final class NameTagDisplayCache {
	/** Duck interface mixed onto {@link Entity} to hold a lazily allocated render-thread entry. */
	public interface EntityAccess {
		@Nullable Entry ephemera$nameTagEntry();

		void ephemera$setNameTagEntry(@Nullable Entry entry);
	}

	/**
	 * Zero-allocation structural snapshot of a bounded vanilla {@link MutableComponent} tree
	 * (max {@value #MAX_SNAP_NODES} nodes, {@value #MAX_SNAP_ARGS} translatable args).
	 *
	 * <p>Every node must be an exact {@link MutableComponent} whose contents are immutable
	 * ({@link PlainTextContents#EMPTY}, {@link PlainTextContents.LiteralContents}, or
	 * {@link TranslatableContents} with primitive/String/Component args) and non-obfuscated.
	 * {@link #matches(Component)} walks the live tree in DFS pre-order verifying exact node
	 * identity, contents identity, {@link Style} identity, sibling count, every recursive sibling
	 * identity, and every translatable argument array element so no in-place mutation (style
	 * change, sibling append/remove/replace, nested child change, or arg-array mutation) can ever
	 * observe a stale cache entry.
	 */
	static final class TreeSnapshot {
		static final int MAX_SNAP_NODES = 12;
		static final int MAX_SNAP_ARGS = 8;

		int nodeCount;
		int argTotal;
		final Component[] nodes = new Component[MAX_SNAP_NODES];
		final ComponentContents[] contents = new ComponentContents[MAX_SNAP_NODES];
		final Style[] styles = new Style[MAX_SNAP_NODES];
		final int[] sibCounts = new int[MAX_SNAP_NODES];
		final Object[][] argArrays = new Object[MAX_SNAP_NODES][];
		final int[] argStarts = new int[MAX_SNAP_NODES];
		final int[] argCounts = new int[MAX_SNAP_NODES];
		final Object[] argVals = new Object[MAX_SNAP_ARGS];

		void clear() {
			if (nodeCount > 0) {
				Arrays.fill(nodes, 0, nodeCount, null);
				Arrays.fill(contents, 0, nodeCount, null);
				Arrays.fill(styles, 0, nodeCount, null);
				Arrays.fill(argArrays, 0, nodeCount, null);
				nodeCount = 0;
			}
			if (argTotal > 0) {
				Arrays.fill(argVals, 0, argTotal, null);
				argTotal = 0;
			}
		}

		boolean capture(@Nullable Component root) {
			clear();
			if (root == null) {
				return true;
			}
			if (!captureNode(root, 0)) {
				clear();
				return false;
			}
			return true;
		}

		private boolean captureNode(Component comp, int depth) {
			if (depth > MAX_COMPONENT_DEPTH || nodeCount >= MAX_SNAP_NODES) {
				return false;
			}
			if (comp.getClass() != MutableComponent.class) {
				return false;
			}
			Style style = comp.getStyle();
			if (style == null || style.isObfuscated()) {
				return false;
			}
			ComponentContents c = comp.getContents();
			int idx = nodeCount++;
			nodes[idx] = comp;
			contents[idx] = c;
			styles[idx] = style;
			argArrays[idx] = null;
			argStarts[idx] = argTotal;
			argCounts[idx] = 0;

			if (c == PlainTextContents.EMPTY || c.getClass() == PlainTextContents.LiteralContents.class) {
				// Immutable plain text contents.
			} else if (c.getClass() == TranslatableContents.class) {
				TranslatableContents tr = (TranslatableContents) c;
				Object[] args = tr.getArgs();
				argArrays[idx] = args;
				if (args != null && args.length > 0) {
					if (argTotal + args.length > MAX_SNAP_ARGS) {
						return false;
					}
					int start = argTotal;
					argStarts[idx] = start;
					argCounts[idx] = args.length;
					argTotal += args.length;
					for (int i = 0; i < args.length; i++) {
						Object arg = args[i];
						argVals[start + i] = arg;
						if (arg instanceof Component child) {
							if (!captureNode(child, depth + 1)) {
								return false;
							}
						} else if (arg != null && !NameTagDisplayCache.isImmutableArg(arg)) {
							return false;
						}
					}
				}
			} else {
				return false;
			}

			List<Component> sibs = comp.getSiblings();
			int sibN = sibs.size();
			sibCounts[idx] = sibN;
			for (int i = 0; i < sibN; i++) {
				if (!captureNode(sibs.get(i), depth + 1)) {
					return false;
				}
			}
			return true;
		}

		boolean matches(@Nullable Component root) {
			if (root == null) {
				return nodeCount == 0;
			}
			if (nodeCount == 0) {
				return false;
			}
			return matchNode(root, 0) == nodeCount;
		}

		private int matchNode(Component comp, int cursor) {
			if (cursor >= nodeCount) {
				return -1;
			}
			if (comp != nodes[cursor]
					|| comp.getStyle() != styles[cursor]
					|| comp.getContents() != contents[cursor]) {
				return -1;
			}
			int next = cursor + 1;
			int aCount = argCounts[cursor];
			Object[] expectedArgs = argArrays[cursor];
			if (expectedArgs != null || aCount > 0) {
				Object[] liveArgs = ((TranslatableContents) contents[cursor]).getArgs();
				if (liveArgs != expectedArgs) {
					return -1;
				}
				if (aCount > 0) {
					if (liveArgs == null || liveArgs.length != aCount) {
						return -1;
					}
					int start = argStarts[cursor];
					for (int i = 0; i < aCount; i++) {
						Object live = liveArgs[i];
						if (live != argVals[start + i]) {
							return -1;
						}
						if (live instanceof Component child) {
							next = matchNode(child, next);
							if (next < 0) {
								return -1;
							}
						}
					}
				}
			}
			List<Component> sibs = comp.getSiblings();
			int sibN = sibCounts[cursor];
			if (sibs.size() != sibN) {
				return -1;
			}
			for (int i = 0; i < sibN; i++) {
				next = matchNode(sibs.get(i), next);
				if (next < 0) {
					return -1;
				}
			}
			return next;
		}
	}

	/** Per-entity cached nametag display component validated by live reference and tree snapshots. */
	public static final class Entry {
		@Nullable Component cachedTag;
		final TreeSnapshot tagSnap = new TreeSnapshot();
		@Nullable PlayerTeam team;
		@Nullable Object scoreboard;
		final TreeSnapshot prefixSnap = new TreeSnapshot();
		final TreeSnapshot suffixSnap = new TreeSnapshot();
		@Nullable Object teamColor;
		@Nullable Object profile;
		@Nullable String profileName;
		final TreeSnapshot customNameSnap = new TreeSnapshot();
		@Nullable EntityType<?> entityType;
		@Nullable UUID uuid;
		@Nullable Language language;
		long textGen;
	}

	private static final int MAX_COMPONENT_DEPTH = 8;
	private static final int MAX_COMPONENT_NODES = 32;

	// 2-way set-associative nametag width cache (512 sets x 2 = 1,024 slots), render thread only.
	private static final int WIDTH_SETS = 512;
	private static final int WIDTH_SET_MASK = WIDTH_SETS - 1;
	private static final int WIDTH_SLOTS = WIDTH_SETS * 2;
	private static final Component[] W_COMP = new Component[WIDTH_SLOTS];
	private static final Font[] W_FONT = new Font[WIDTH_SLOTS];
	private static final Language[] W_LANG = new Language[WIDTH_SLOTS];
	private static final long[] W_GEN = new long[WIDTH_SLOTS];
	private static final int[] W_VAL = new int[WIDTH_SLOTS];
	private static final TreeSnapshot[] W_SNAP = new TreeSnapshot[WIDTH_SLOTS];
	private static final byte[] W_VICTIM = new byte[WIDTH_SETS];

	private static volatile int baseHooksClean = -1;
	private static volatile int fontHooksClean = -1;
	private static volatile boolean cachedTagMutated;

	private static final ClassValue<Boolean> ENTITY_ELIGIBLE = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			try {
				if (!Entity.class.isAssignableFrom(type)) {
					return false;
				}
				// Fabric API mixes into Entity/LivingEntity/Player (attachments, events, particles,
				// fluids, lifecycle, permissions) without hooking display/team/name methods; fail
				// closed if any non-Fabric third-party mod adds hooks to any class in the hierarchy.
				for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
					if (ClientMixinIntrospection.hasNonNameTagEntityHooks(c)) {
						return false;
					}
				}
				Method getDisplayName = type.getMethod("getDisplayName");
				Class<?> dispDecl = getDisplayName.getDeclaringClass();
				if (dispDecl != Entity.class && dispDecl != Player.class) {
					return false;
				}
				Method getName = type.getMethod("getName");
				Class<?> nameDecl = getName.getDeclaringClass();
				if (nameDecl != Entity.class && nameDecl != Player.class) {
					return false;
				}
				Method getTeam = type.getMethod("getTeam");
				if (getTeam.getDeclaringClass() != Entity.class) {
					return false;
				}
				Method getScoreName = type.getMethod("getScoreboardName");
				Class<?> scoreDecl = getScoreName.getDeclaringClass();
				if (scoreDecl != Entity.class && scoreDecl != Player.class) {
					return false;
				}
				Method getCustomName = type.getMethod("getCustomName");
				if (getCustomName.getDeclaringClass() != Entity.class) {
					return false;
				}
				if (findDeclaringClassNoArgs(type, "getTypeName") != Entity.class) {
					return false;
				}
				return true;
			} catch (Throwable ignored) {
				return false;
			}
		}
	};

	private static @Nullable Class<?> findDeclaringClassNoArgs(Class<?> type, String methodName) {
		for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
			try {
				c.getDeclaredMethod(methodName);
				return c;
			} catch (NoSuchMethodException ignored) {
				// Walk superclass chain.
			}
		}
		return null;
	}

	private static final ClassValue<Boolean> RENDERER_ELIGIBLE = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			try {
				if (!EntityRenderer.class.isAssignableFrom(type)) {
					return false;
				}
				for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
					if (ClientMixinIntrospection.hasForeignMethodHooks(c)) {
						return false;
					}
					if (c != EntityRenderer.class) {
						for (Method m : c.getDeclaredMethods()) {
							if ("getNameTag".equals(m.getName()) && m.getParameterCount() == 1
									&& Entity.class.isAssignableFrom(m.getParameterTypes()[0])) {
								return false;
							}
						}
					}
				}
				return true;
			} catch (Throwable ignored) {
				return false;
			}
		}
	};

	private NameTagDisplayCache() {}

	private static boolean areBaseHooksClean() {
		int clean = baseHooksClean;
		if (clean < 0) {
			boolean ok = !ClientMixinIntrospection.hasNonNameTagEntityHooks(Entity.class)
				&& !ClientMixinIntrospection.hasNonNameTagEntityHooks(Player.class)
				&& !ClientMixinIntrospection.hasForeignMethodHooks(PlayerTeam.class)
				&& !ClientMixinIntrospection.hasForeignMethodHooks(EntityRenderer.class);
			clean = ok ? 1 : 0;
			baseHooksClean = clean;
		}
		return clean == 1;
	}

	private static boolean isFontClean(Font font) {
		if (font == null || font.getClass() != Font.class) {
			return false;
		}
		int clean = fontHooksClean;
		if (clean < 0) {
			clean = ClientMixinIntrospection.hasForeignMethodHooks(Font.class) ? 0 : 1;
			fontHooksClean = clean;
		}
		return clean == 1;
	}

	/** Clears cached nametag widths on resource reload, font reload, or world switch. */
	public static void invalidateWidths() {
		Arrays.fill(W_COMP, null);
		Arrays.fill(W_FONT, null);
		Arrays.fill(W_LANG, null);
		Arrays.fill(W_GEN, 0L);
		for (int i = 0; i < WIDTH_SLOTS; i++) {
			TreeSnapshot snap = W_SNAP[i];
			if (snap != null) {
				snap.clear();
			}
		}
	}

	/**
	 * Returns a cached nametag display component for {@code entity} when every live name/team/
	 * language/generation dependency and deep component snapshot matches, or returns {@code null}
	 * on miss so the caller invokes vanilla {@code entity.getDisplayName()} and calls {@link #storeNameTag}.
	 */
	public static @Nullable Component lookupNameTag(EntityRenderer<?, ?> renderer, Entity entity) {
		if (cachedTagMutated
				|| entity == null || renderer == null
				|| !GuiFeatures.get().fastLtrText
				|| !RenderSystem.isOnRenderThread()
				|| !(entity instanceof EntityAccess access)
				|| !areBaseHooksClean()
				|| !ENTITY_ELIGIBLE.get(entity.getClass())
				|| !RENDERER_ELIGIBLE.get(renderer.getClass())) {
			return null;
		}
		Entry e = access.ephemera$nameTagEntry();
		if (e == null || e.cachedTag == null) {
			return null;
		}
		// Deep self-mutation guard: if any downstream caller/mod mutated the returned
		// MutableComponent anywhere in its tree, discard immediately and disable both caches.
		if (!e.tagSnap.matches(e.cachedTag)) {
			e.cachedTag = null;
			e.tagSnap.clear();
			cachedTagMutated = true;
			invalidateWidths();
			return null;
		}
		Language lang = Language.getInstance();
		long textGen = WorldPreparedTextCache.generation();
		if (e.language != lang || e.textGen != textGen) {
			return null;
		}
		PlayerTeam team = entity.getTeam();
		if (e.team != team) {
			return null;
		}
		if (team != null) {
			Component prefix = team.getPlayerPrefix();
			Component suffix = team.getPlayerSuffix();
			if (e.scoreboard != team.getScoreboard()
					|| e.teamColor != team.getColor()
					|| !e.prefixSnap.matches(prefix)
					|| !e.suffixSnap.matches(suffix)) {
				return null;
			}
		}
		if (entity instanceof Player player) {
			GameProfile profile = player.getGameProfile();
			if (profile == null || e.profile != profile || e.profileName != profile.name()) {
				return null;
			}
			return e.cachedTag;
		}
		Component customName = liveCustomName(entity);
		if (customName == null
				|| e.entityType != entity.getType()
				|| e.uuid != entity.getUUID()
				|| !e.customNameSnap.matches(customName)) {
			return null;
		}
		return e.cachedTag;
	}

	/** Stores a freshly computed nametag display component if all inputs and output are statically safe. */
	public static void storeNameTag(EntityRenderer<?, ?> renderer, Entity entity, @Nullable Component built) {
		if (cachedTagMutated
				|| built == null || entity == null || renderer == null
				|| !GuiFeatures.get().fastLtrText
				|| !RenderSystem.isOnRenderThread()
				|| !(entity instanceof EntityAccess access)
				|| !areBaseHooksClean()
				|| !ENTITY_ELIGIBLE.get(entity.getClass())
				|| !RENDERER_ELIGIBLE.get(renderer.getClass())) {
			return;
		}
		Component customName = entity instanceof Player ? null : liveCustomName(entity);
		if (!(entity instanceof Player) && customName == null) {
			// Skip non-players without an explicit custom name (avoids dynamic mob type names).
			Entry existing = access.ephemera$nameTagEntry();
			if (existing != null) {
				existing.cachedTag = null;
				existing.tagSnap.clear();
			}
			return;
		}
		PlayerTeam team = entity.getTeam();
		Component prefix = team != null ? team.getPlayerPrefix() : null;
		Component suffix = team != null ? team.getPlayerSuffix() : null;
		Entry e = access.ephemera$nameTagEntry();
		if (e == null) {
			e = new Entry();
			access.ephemera$setNameTagEntry(e);
		}
		if (!e.tagSnap.capture(built)
				|| !e.prefixSnap.capture(prefix)
				|| !e.suffixSnap.capture(suffix)
				|| !e.customNameSnap.capture(customName)) {
			e.cachedTag = null;
			e.tagSnap.clear();
			e.prefixSnap.clear();
			e.suffixSnap.clear();
			e.customNameSnap.clear();
			return;
		}
		e.cachedTag = built;
		e.team = team;
		e.scoreboard = team != null ? team.getScoreboard() : null;
		e.teamColor = team != null ? team.getColor() : null;
		if (entity instanceof Player player) {
			GameProfile profile = player.getGameProfile();
			e.profile = profile;
			e.profileName = profile != null ? profile.name() : null;
			e.entityType = null;
			e.uuid = null;
		} else {
			e.profile = null;
			e.profileName = null;
			e.entityType = entity.getType();
			e.uuid = entity.getUUID();
		}
		e.language = Language.getInstance();
		e.textGen = WorldPreparedTextCache.generation();
	}

	private static @Nullable Component liveCustomName(Entity entity) {
		if (entity instanceof EntityCustomNameCacheAccess cache && cache.ephemera$isCustomNameCacheActive()) {
			return cache.ephemera$cachedCustomName();
		}
		return entity.getCustomName();
	}

	/**
	 * Looks up a cached {@link Font#width(FormattedText)} result for a verified unchanged nametag
	 * {@link Component}, returning {@code -1} on miss, mutation, or bypass.
	 */
	public static int lookupWidth(Font font, FormattedText text) {
		if (cachedTagMutated
				|| !(text instanceof Component comp)
				|| !GuiFeatures.get().fastLtrText
				|| !RenderSystem.isOnRenderThread()
				|| !isFontClean(font)) {
			return -1;
		}
		return lookupWidthInternal(font, comp, Language.getInstance(), WorldPreparedTextCache.generation());
	}

	static int lookupWidthInternal(@Nullable Font font, Component comp, @Nullable Language lang, long gen) {
		int set = mixWidthSlot(comp, font);
		int s0 = set << 1;
		if (W_COMP[s0] == comp && W_FONT[s0] == font && W_LANG[s0] == lang && W_GEN[s0] == gen) {
			TreeSnapshot snap = W_SNAP[s0];
			if (snap != null && snap.matches(comp)) {
				W_VICTIM[set] = 1;
				return W_VAL[s0];
			}
			clearWidthSlot(s0);
			return -1;
		}
		int s1 = s0 + 1;
		if (W_COMP[s1] == comp && W_FONT[s1] == font && W_LANG[s1] == lang && W_GEN[s1] == gen) {
			TreeSnapshot snap = W_SNAP[s1];
			if (snap != null && snap.matches(comp)) {
				W_VICTIM[set] = 0;
				return W_VAL[s1];
			}
			clearWidthSlot(s1);
			return -1;
		}
		return -1;
	}

	/** Stores a freshly measured nametag width if the font is non-deferred and the tree snapshots cleanly. */
	public static void storeWidth(Font font, FormattedText text, int width) {
		if (cachedTagMutated
				|| width < 0
				|| !(text instanceof Component comp)
				|| WorldPreparedTextCache.isDeferred()
				|| !GuiFeatures.get().fastLtrText
				|| !RenderSystem.isOnRenderThread()
				|| !isFontClean(font)) {
			return;
		}
		storeWidthInternal(font, comp, width, Language.getInstance(), WorldPreparedTextCache.generation());
	}

	static boolean storeWidthInternal(@Nullable Font font, Component comp, int width, @Nullable Language lang, long gen) {
		if (width < 0) {
			return false;
		}
		int set = mixWidthSlot(comp, font);
		int s0 = set << 1;
		int slot;
		if (W_COMP[s0] == comp && W_FONT[s0] == font) {
			slot = s0;
		} else if (W_COMP[s0 + 1] == comp && W_FONT[s0 + 1] == font) {
			slot = s0 + 1;
		} else {
			slot = s0 + (W_VICTIM[set] & 1);
		}
		TreeSnapshot snap = W_SNAP[slot];
		if (snap == null) {
			snap = new TreeSnapshot();
			W_SNAP[slot] = snap;
		}
		if (!snap.capture(comp)) {
			clearWidthSlot(slot);
			return false;
		}
		W_VICTIM[set] = (byte) ((slot ^ 1) & 1);
		W_COMP[slot] = comp;
		W_FONT[slot] = font;
		W_LANG[slot] = lang;
		W_GEN[slot] = gen;
		W_VAL[slot] = width;
		return true;
	}

	private static void clearWidthSlot(int slot) {
		W_COMP[slot] = null;
		W_FONT[slot] = null;
		W_LANG[slot] = null;
		W_GEN[slot] = 0L;
		TreeSnapshot snap = W_SNAP[slot];
		if (snap != null) {
			snap.clear();
		}
	}

	private static int mixWidthSlot(Component comp, @Nullable Font font) {
		int h = System.identityHashCode(comp) * 0x9E3779B9 ^ System.identityHashCode(font);
		h ^= h >>> 16;
		return h & WIDTH_SET_MASK;
	}

	/**
	 * True only when the component tree contains exclusively static {@link PlainTextContents} or
	 * {@link TranslatableContents} (with primitive/string/safe-component args) and no obfuscated
	 * styling, within strict depth and node bounds.
	 */
	public static boolean isSafeStaticComponent(@Nullable Component component) {
		if (component == null) {
			return true;
		}
		int[] budget = {MAX_COMPONENT_NODES};
		return checkStaticTree(component, 0, budget);
	}

	private static boolean checkStaticTree(Component component, int depth, int[] budget) {
		if (depth > MAX_COMPONENT_DEPTH || --budget[0] < 0) {
			return false;
		}
		if (component.getClass() != MutableComponent.class) {
			return false;
		}
		Style style = component.getStyle();
		if (style == null || style.isObfuscated()) {
			return false;
		}
		ComponentContents contents = component.getContents();
		if (contents == PlainTextContents.EMPTY || contents.getClass() == PlainTextContents.LiteralContents.class) {
			// Safe literal / empty text.
		} else if (contents.getClass() == TranslatableContents.class) {
			Object[] args = ((TranslatableContents) contents).getArgs();
			if (args != null) {
				for (Object arg : args) {
					if (arg instanceof Component child) {
						if (!checkStaticTree(child, depth + 1, budget)) {
							return false;
						}
					} else if (arg != null && !isImmutableArg(arg)) {
						return false;
					}
				}
			}
		} else {
			return false;
		}
		List<Component> siblings = component.getSiblings();
		for (int i = 0, n = siblings.size(); i < n; i++) {
			if (!checkStaticTree(siblings.get(i), depth + 1, budget)) {
				return false;
			}
		}
		return true;
	}

	static boolean isImmutableArg(Object arg) {
		Class<?> cls = arg.getClass();
		return cls == String.class
			|| cls == Integer.class
			|| cls == Long.class
			|| cls == Short.class
			|| cls == Byte.class
			|| cls == Float.class
			|| cls == Double.class
			|| cls == Boolean.class
			|| cls == Character.class
			|| cls == java.math.BigInteger.class
			|| cls == java.math.BigDecimal.class;
	}
}
