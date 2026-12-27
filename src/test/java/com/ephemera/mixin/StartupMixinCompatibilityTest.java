package com.ephemera.mixin;

import com.ephemera.core.config.EphemeraConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;

final class StartupMixinCompatibilityTest {
	@Test
	void savedParallelStartupCannotLaunchClassLoadingWorkers() {
		var plugin = new EphemeraClientMixinPlugin();
		var cfg = new EphemeraConfig();
		cfg.loadingParallelStartup = true;
		assertFalse(plugin.isConfigEnabled("StartupBeginMixin", cfg));
		assertFalse(plugin.isConfigEnabled("CrashReportPreloadMixin", cfg));
	}
}
