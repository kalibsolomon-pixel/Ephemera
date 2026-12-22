package com.ephemera.engine.common;

/**
 * Names of game classes and members, for the few lookups that go by name. The game ships readable
 * names since 26.1, so here they are the names in the source. The 1.21.11 build replaces this class.
 */
public final class GameNames {
	private GameNames() {}

	/** What a method or field is called while the game runs. */
	public static String member(String name) {
		return name;
	}

	/** The readable name of a class, from its name while the game runs. */
	public static String readableClass(String runtimeName) {
		return runtimeName;
	}
}
