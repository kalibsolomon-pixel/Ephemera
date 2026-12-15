package com.ephemera.mixin.common;

import net.minecraft.gizmos.GizmoCollector;
import net.minecraft.gizmos.Gizmos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Gizmos.class)
public interface GizmosCollectorAccess {
	@Accessor("collector")
	static ThreadLocal<GizmoCollector> ephemera$collector() {
		throw new AssertionError();
	}
}
