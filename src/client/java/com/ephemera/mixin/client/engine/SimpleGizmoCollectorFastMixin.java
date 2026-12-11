package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.FastGizmoCollector;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.gizmos.SimpleGizmoCollector;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Avoids allocating a fresh {@code ArrayList}, {@code @WrapMethod} {@code Operation} closure, and
 * {@code Predicate} lambda in {@link SimpleGizmoCollector#drainGizmos()} (and returns
 * {@link List#of()} immediately when no gizmos are queued).
 */
@Mixin(SimpleGizmoCollector.class)
abstract class SimpleGizmoCollectorFastMixin implements FastGizmoCollector {
    @Shadow @Final private List<SimpleGizmoCollector.GizmoInstance> gizmos;
    @Shadow @Final private List<SimpleGizmoCollector.GizmoInstance> temporaryGizmos;

    @Override
    public boolean ephemera$isEmpty() {
        return this.gizmos.isEmpty() && this.temporaryGizmos.isEmpty();
    }

    /**
     * @author Ephemera
     * @reason Zero-allocation fast-exit when empty and lambda-free expiration sweep when non-empty.
     *         Gated at load time by {@code engineIdleShortCircuits}.
     */
    @Overwrite
    public List<SimpleGizmoCollector.GizmoInstance> drainGizmos() {
        List<SimpleGizmoCollector.GizmoInstance> persistent = this.gizmos;
        List<SimpleGizmoCollector.GizmoInstance> temp = this.temporaryGizmos;
        if (persistent.isEmpty() && temp.isEmpty()) {
            return List.of();
        }
        ArrayList<SimpleGizmoCollector.GizmoInstance> drained = new ArrayList<>(persistent.size() + temp.size());
        drained.addAll(persistent);
        drained.addAll(temp);
        long now = Util.getMillis();
        for (int i = persistent.size() - 1; i >= 0; i--) {
            if (persistent.get(i).getExpireTimeMillis() < now) {
                persistent.remove(i);
            }
        }
        temp.clear();
        return drained;
    }
}
