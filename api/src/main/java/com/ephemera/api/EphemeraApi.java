package com.ephemera.api;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Public entry point for Aurora Client and third-party mods to discover and
 * integrate with Ephemera without coupling to internal rendering classes.
 */
public final class EphemeraApi {
	private static final AtomicReference<Registration> STATE = new AtomicReference<>(new Registration(null, 0L));

	private EphemeraApi() {}

	public static Optional<Service> get() {
		return Optional.ofNullable(STATE.get().service());
	}

	/** Allocation-free equivalent of {@link #get()} for render-thread hot paths. */
	public static Service getOrNull() {
		return STATE.get().service();
	}

	/** Returns the current service and its monotonically increasing publication generation atomically. */
	public static Registration currentRegistration() {
		return STATE.get();
	}

	public static boolean isAvailable() {
		return STATE.get().service() != null;
	}

	public static void register(Service service) {
		STATE.updateAndGet(prev -> new Registration(service, prev.generation() + 1L));
	}

	public record Registration(Service service, long generation) {}

	public interface Service {
		String version();

		EphemeraCapabilities capabilities();

		EphemeraVisibilityProvider visibility();

		EphemeraShaderHooks shaders();

		default EphemeraSettingsBridge settings() {
			return null;
		}
	}
}
