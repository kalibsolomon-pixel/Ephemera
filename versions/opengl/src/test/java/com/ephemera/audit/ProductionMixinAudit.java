package com.ephemera.audit;

import com.ephemera.core.diagnostics.MixinHealth;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import org.spongepowered.asm.mixin.MixinEnvironment;

import java.util.HashSet;
import java.util.Set;

/** Runs only in the isolated Fabric verification process, before a window or account is needed. */
public final class ProductionMixinAudit implements PreLaunchEntrypoint {
	@Override
	public void onPreLaunch() {
		String names = System.getProperty("ephemera.audit.expected");
		if (names == null) throw new IllegalStateException("The audit mod is for Gradle verification only");
		Set<String> expected = Set.of(names.split(","));
		MixinEnvironment.getCurrentEnvironment().audit();
		System.out.println(MixinHealth.summary());
		if (MixinHealth.hasAnyFailure() || !MixinHealth.confirmedApplied().equals(expected)) {
			var missing = new HashSet<>(expected);
			missing.removeAll(MixinHealth.confirmedApplied());
			throw new AssertionError("Missing mixins " + missing + ", failures " + MixinHealth.failed());
		}
		System.exit(0);
	}
}
