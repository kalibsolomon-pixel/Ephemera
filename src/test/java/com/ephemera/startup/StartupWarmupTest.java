package com.ephemera.startup;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class StartupWarmupTest {
	@Test
	void smallProcessorsKeepTheirCoresForTheGame() {
		assertEquals(0, StartupWarmup.threads(2));
		assertEquals(1, StartupWarmup.threads(4));
		assertEquals(1, StartupWarmup.threads(6));
		assertEquals(2, StartupWarmup.threads(8));
		assertEquals(2, StartupWarmup.threads(32));
	}

	/** A stale list is harmless but useless, so it must not drift far from the game. */
	@Test
	void theListNamesClassesOfThisVersion() {
		String[] names = StartupWarmup.classes();
		assertTrue(names.length > 5000);
		assertEquals(names.length, new HashSet<>(Arrays.asList(names)).size());
		ClassLoader loader = getClass().getClassLoader();
		long known = Arrays.stream(names).filter(name -> loader.getResource(name.replace('.', '/') + ".class") != null).count();
		assertTrue(known > names.length * 0.9, known + " of " + names.length);
	}

	/** Otherwise a background thread would hold a library class while it waits for Mixin. */
	@Test
	void theListStartsWithEveryLibraryClassThatGameClassesExtend() throws Exception {
		List<String> names = Arrays.asList(StartupWarmup.classes());
		int end = names.indexOf("");
		Set<String> libraries = new HashSet<>(names.subList(0, end));
		assertTrue(names.subList(end + 1, names.size()).stream().allMatch(StartupWarmupTest::game));
		Set<String> missing = new TreeSet<>();
		Set<Class<?>> seen = new HashSet<>();
		for (String name : names.subList(end + 1, names.size())) {
			try {
				collect(Class.forName(name, false, getClass().getClassLoader()), libraries, missing, seen);
			} catch (ClassNotFoundException | LinkageError otherVersion) {
				// The list covers several versions.
			}
		}
		assertEquals(Set.of(), missing);
	}

	private static void collect(Class<?> type, Set<String> libraries, Set<String> missing, Set<Class<?>> seen) {
		if (type == null || type.getClassLoader() == null || !seen.add(type)) return;
		// Loom shows the interfaces that Fabric API adds to game classes with its own mixins.
		if (type.getName().startsWith("net.fabricmc.fabric.")) return;
		if (!game(type.getName()) && !libraries.contains(type.getName())) missing.add(type.getName());
		collect(type.getSuperclass(), libraries, missing, seen);
		for (Class<?> parent : type.getInterfaces()) collect(parent, libraries, missing, seen);
	}

	private static boolean game(String name) {
		return name.startsWith("net.minecraft.") || name.startsWith("com.mojang.blaze3d.") || name.startsWith("com.mojang.math.")
			|| name.startsWith("com.mojang.realmsclient.") || name.startsWith("com.mojang.renderpearl.");
	}
}
