package com.ephemera.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class IrisShadowPolicyTest {
	public interface Pipeline {
		boolean shouldDisableVanillaEntityShadows();
	}

	public static final class Iris {
		private static final Iris INSTANCE = new Iris();
		private Pipeline current;
		public static Iris getPipelineManager() { return INSTANCE; }
		public Pipeline getPipelineNullable() { return current; }
	}

	@Test
	void onlySkipForAnExplicitOptOutOnTheCurrentPipeline() {
		assertNull(IrisShadowPolicy.bind(Object.class));
		IrisShadowPolicy policy = IrisShadowPolicy.bind(Iris.class);
		assertNotNull(policy);
		assertFalse(policy.suppressed());
		try {
			Iris.INSTANCE.current = () -> true;
			assertTrue(policy.suppressed());
			Iris.INSTANCE.current = () -> false;
			assertFalse(policy.suppressed());
			Iris.INSTANCE.current = () -> { throw new LinkageError(); };
			assertFalse(policy.suppressed());
			Iris.INSTANCE.current = () -> true;
			assertFalse(policy.suppressed());
		} finally {
			Iris.INSTANCE.current = null;
		}
	}
}
