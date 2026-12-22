package com.ephemera.render.gui;

import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** One frame of disconnected nodes. Each parent can own exactly one up link. */
public final class GuiNodePool<N> {
	static final int LIMIT = 512;
	// Match strata in encounter order. Reversing roots also reverses their usable chain
	// depths and forces new allocations every frame for asymmetric HUD layers.
	private final ArrayDeque<N> roots = new ArrayDeque<>();
	private final IdentityHashMap<N, N> children = new IdentityHashMap<>();

	public static boolean safeLayout(Class<?> node) {
		try {
			if (node.getSuperclass() != Object.class) return false;
			Set<String> lists = Set.of("elementStates", "itemStates", "textStates", "picturesInPictureStates", "glyphStates");
			int fields = 0;
			for (var field : node.getDeclaredFields()) {
				String name = field.getName();
				if (Modifier.isStatic(field.getModifiers()) || name.startsWith("ephemera$")) continue;
				boolean link = name.equals("parent") || name.equals("up");
				if (link ? field.getType() != node : !lists.contains(name) || field.getType() != List.class) return false;
				if (Modifier.isFinal(field.getModifiers()) != name.equals("parent")) return false;
				fields++;
			}
			return fields == 7;
		} catch (LinkageError | SecurityException failure) {
			return false;
		}
	}

	public void clear() {
		roots.clear();
		children.clear();
	}

	public void recycle(N parent, N node) {
		if (roots.size() + children.size() >= LIMIT) return;
		if (parent == null) roots.add(node);
		else children.put(parent, node);
	}

	public N take(N parent) {
		if (parent != null) return children.remove(parent);
		return roots.pollFirst();
	}
}
