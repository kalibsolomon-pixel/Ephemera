package com.ephemera.visuals;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Optional optimization matching Iris's entity shadow submission check. The v0 API's shadow
 * pass flag has a different meaning. Some packs keep vanilla ground shadows. Only skip their
 * extraction if this exact pipeline query succeeds, including after a dimension or pack change.
 */
final class IrisShadowPolicy {
	private final MethodHandle pipeline;
	private final MethodHandle disable;
	private boolean failed;

	private IrisShadowPolicy(MethodHandle pipeline, MethodHandle disable) {
		this.pipeline = pipeline;
		this.disable = disable;
	}

	static IrisShadowPolicy find() {
		try {
			return bind(Class.forName("net.irisshaders.iris.Iris", false, IrisShadowPolicy.class.getClassLoader()));
		} catch (ClassNotFoundException | RuntimeException | LinkageError unavailable) {
			return null;
		}
	}

	static IrisShadowPolicy bind(Class<?> iris) {
		try {
			var lookup = MethodHandles.publicLookup();
			var manager = lookup.unreflect(iris.getMethod("getPipelineManager"));
			var pipeline = lookup.unreflect(manager.type().returnType().getMethod("getPipelineNullable"));
			var disable = lookup.findVirtual(pipeline.type().returnType(), "shouldDisableVanillaEntityShadows",
				MethodType.methodType(boolean.class));
			return new IrisShadowPolicy(
				MethodHandles.collectArguments(pipeline, 0, manager).asType(MethodType.methodType(Object.class)),
				disable.asType(MethodType.methodType(boolean.class, Object.class)));
		} catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
			return null;
		}
	}

	boolean suppressed() {
		if (failed) return false;
		try {
			Object current = (Object) pipeline.invokeExact();
			return current != null && (boolean) disable.invokeExact(current);
		} catch (Throwable unavailable) {
			// This is a per-entity path. Avoid repeating a broken call for the rest of the session.
			failed = true;
			return false;
		}
	}
}
