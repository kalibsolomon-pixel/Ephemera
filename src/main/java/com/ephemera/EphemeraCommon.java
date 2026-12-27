package com.ephemera;

import com.ephemera.core.config.ConfigStore;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.engine.common.EntityClassIndex;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

public final class EphemeraCommon implements ModInitializer {
	public static final String MOD_ID = "ephemera";
	public static final Logger LOGGER = LoggerFactory.getLogger("Ephemera");

	private static volatile EphemeraConfig config;
	private static volatile ConfigStore configStore;
	private static volatile Runnable backgroundWorkerHook;
	private static volatile Runnable backgroundWorkerExitHook;
	private static volatile java.util.concurrent.ForkJoinPool backgroundPool;

	public static void setBackgroundWorkerHook(Runnable hook) {
		backgroundWorkerHook = hook;
	}

	public static void setBackgroundWorkerExitHook(Runnable hook) {
		backgroundWorkerExitHook = hook;
	}

	public static void configureCurrentBackgroundWorker() {
		Runnable hook = backgroundWorkerHook;
		if (hook != null) {
			hook.run();
		}
	}

	public static void unregisterCurrentBackgroundWorker() {
		Runnable hook = backgroundWorkerExitHook;
		if (hook != null) {
			hook.run();
		}
	}

	public static void registerBackgroundPool(java.util.concurrent.ForkJoinPool pool) {
		backgroundPool = pool;
	}

	public static java.util.concurrent.ForkJoinPool backgroundPool() {
		return backgroundPool;
	}

	public static EphemeraConfig config() {
		EphemeraConfig current = config;
		if (current == null) {
			synchronized (EphemeraCommon.class) {
				if (config == null) {
					Path path = FabricLoader.getInstance().getConfigDir().resolve("ephemera.json");
					configStore = new ConfigStore(path);
					config = configStore.load();
				}
				current = config;
			}
		}
		return current;
	}

	public static void saveConfig() {
		ConfigStore store = configStore;
		EphemeraConfig current = config;
		if (store != null && current != null) {
			store.save(current);
		}
	}

	@Override
	public void onInitialize() {
		config();
		// Warm the collision fast-path class indexes off the ticking thread when the fast paths
		// are enabled; blocks registered later by other mods fall back to lazy population on
		// first use.
		if (config().engineFastCollisions) {
			EntityClassIndex.prepopulate();
		}
		String mc = FabricLoader.getInstance().getModContainer("minecraft")
			.map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
		LOGGER.info("Ephemera common engine initialized (mc {})", mc);
	}
}
