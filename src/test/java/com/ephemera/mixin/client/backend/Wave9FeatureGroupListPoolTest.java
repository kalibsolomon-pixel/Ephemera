package com.ephemera.mixin.client.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ephemera.render.backend.RenderThreadListPool;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 9A feature-group list recycling: {@link PreparedFrameListRecycleMixin}'s
 * {@code clearGroups} replacement must leave the map exactly as vanilla's
 * {@code removeIf(lambda$clearGroups$0)} does (the real vanilla predicate is used for comparison)
 * while parking the dropped lists, and {@link PhaseSubmitGrouperPoolMixin} must hand those lists
 * back for missing keys only. Pool test hooks are package-private, so they are reached reflectively.
 */
final class Wave9FeatureGroupListPoolTest {
	private static final String PREPARED_FRAME = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame";

	@BeforeEach
	void openPool() throws Exception {
		poolHook("reset").invoke(null);
		poolHook("bindRenderThread", Thread.class).invoke(null, Thread.currentThread());
		poolHook("setFeatureGroupGate", int.class).invoke(null, 1);
	}

	@AfterEach
	void closePool() throws Exception {
		poolHook("reset").invoke(null);
		poolHook("bindRenderThread", Thread.class).invoke(null, (Object) null);
		poolHook("setFeatureGroupGate", int.class).invoke(null, -1);
	}

	private static Method poolHook(String name, Class<?>... params) throws Exception {
		Method m = RenderThreadListPool.class.getDeclaredMethod(name, params);
		m.setAccessible(true);
		return m;
	}

	private static int pooledCount() throws Exception {
		return (int) poolHook("pooledCount").invoke(null);
	}

	@SuppressWarnings("unchecked")
	private static Predicate<List<?>> vanillaClearPredicate() throws Exception {
		Method lambda = Class.forName(PREPARED_FRAME).getDeclaredMethod("lambda$clearGroups$0", List.class);
		lambda.setAccessible(true);
		return list -> {
			try {
				return (boolean) lambda.invoke(null, list);
			} catch (ReflectiveOperationException e) {
				throw new AssertionError(e);
			}
		};
	}

	private static boolean recycleDropped(Map<Object, List<Object>> map, Predicate<?> vanilla) throws Exception {
		Method m = PreparedFrameListRecycleMixin.class.getDeclaredMethod(
			"ephemera$recycleDroppedGroupLists", java.util.Collection.class, Predicate.class);
		m.setAccessible(true);
		return (boolean) m.invoke(null, map.values(), vanilla);
	}

	private static Object getOrBorrow(Map<Object, Object> map, Object key, Function<Object, Object> vanilla) throws Exception {
		Method m = PhaseSubmitGrouperPoolMixin.class.getDeclaredMethod(
			"ephemera$getOrBorrow", Map.class, Object.class, Function.class);
		m.setAccessible(true);
		return m.invoke(null, map, key, vanilla);
	}

	private static Map<Object, List<Object>> sampleGroups(Object[] keys) {
		Map<Object, List<Object>> map = new IdentityHashMap<>();
		map.put(keys[0], new ArrayList<>());
		map.put(keys[1], new ArrayList<>(List.of("group-a", "group-b")));
		map.put(keys[2], new ArrayList<>());
		map.put(keys[3], new ArrayList<>(List.of("group-c")));
		return map;
	}

	@Test
	void matchesVanillaClearGroupsAndParksDroppedLists() throws Exception {
		Object[] keys = {new Object(), new Object(), new Object(), new Object()};
		Map<Object, List<Object>> vanillaMap = sampleGroups(keys);
		boolean vanillaRemoved = vanillaMap.values().removeIf((Predicate) vanillaClearPredicate());

		Map<Object, List<Object>> map = sampleGroups(keys);
		List<Object> dropped0 = map.get(keys[0]);
		List<Object> dropped2 = map.get(keys[2]);
		List<Object> kept1 = map.get(keys[1]);
		boolean removed = recycleDropped(map, vanillaClearPredicate());

		assertEquals(vanillaRemoved, removed);
		assertEquals(vanillaMap.keySet(), map.keySet());
		for (Object key : map.keySet()) {
			assertTrue(map.get(key).isEmpty(), "kept lists are cleared like vanilla");
		}
		assertSame(kept1, map.get(keys[1]), "kept lists stay in the map by identity");
		assertEquals(2, pooledCount());

		Map<Object, Object> next = new IdentityHashMap<>();
		Object first = getOrBorrow(next, keys[0], k -> new ArrayList<>());
		Object second = getOrBorrow(next, keys[2], k -> new ArrayList<>());
		// IdentityHashMap iteration order decides which dropped list was parked last
		assertNotSame(first, second);
		assertTrue((first == dropped0 || first == dropped2) && (second == dropped0 || second == dropped2),
			"both borrowed lists are the dropped ones");
		assertTrue(((List<?>) first).isEmpty() && ((List<?>) second).isEmpty());
		assertEquals(0, pooledCount());
	}

	@Test
	void secondPassWithNothingDroppedReportsNoRemoval() throws Exception {
		Object key = new Object();
		Map<Object, List<Object>> map = new IdentityHashMap<>();
		map.put(key, new ArrayList<>(List.of("x")));
		assertFalse(recycleDropped(map, vanillaClearPredicate()));
		assertTrue(map.get(key).isEmpty());
		assertTrue(recycleDropped(map, vanillaClearPredicate()), "an empty list is removed on the next pass");
		assertTrue(map.isEmpty());
		assertEquals(1, pooledCount());
	}

	@Test
	void oversizedKeptListIsTrimmedButStillKept() throws Exception {
		Object key = new Object();
		ArrayList<Object> big = new ArrayList<>();
		for (int i = 0; i < 5000; i++) {
			big.add(i);
		}
		Map<Object, List<Object>> map = new IdentityHashMap<>();
		map.put(key, big);
		recycleDropped(map, vanillaClearPredicate());
		assertSame(big, map.get(key));
		assertTrue(big.isEmpty());
	}

	@Test
	void presentKeysAreReturnedUnchangedAndMissingKeysBorrow() throws Exception {
		Object key = new Object();
		ArrayList<Object> parked = new ArrayList<>();
		assertTrue(RenderThreadListPool.recycle(parked));

		Map<Object, Object> map = new IdentityHashMap<>();
		Object existing = new ArrayList<>(List.of("live"));
		Object other = new Object();
		map.put(other, existing);
		assertSame(existing, getOrBorrow(map, other, k -> {
			throw new AssertionError("present key must not compute");
		}));
		assertEquals(1, pooledCount(), "a hit must not borrow");

		Object borrowed = getOrBorrow(map, key, k -> {
			throw new AssertionError("pooling path must not call the vanilla factory");
		});
		assertSame(parked, borrowed);
		assertSame(parked, map.get(key));
	}

	@Test
	void steadyNonEmptyIdentityMapPassAllocatesZeroBytes() throws Exception {
		Object k1 = new Object();
		Object k2 = new Object();
		ArrayList<Object> l1 = new ArrayList<>();
		ArrayList<Object> l2 = new ArrayList<>();
		IdentityHashMap<Object, List<Object>> map = new IdentityHashMap<>();
		map.put(k1, l1);
		map.put(k2, l2);

		// Simulate Sponge Mixin's uninitialized @Unique fields (no mixin <init> merged into target class).
		var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		unsafeField.setAccessible(true);
		var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
		final class UninitTarget extends PreparedFrameListRecycleMixin {}
		PreparedFrameListRecycleMixin instance = (PreparedFrameListRecycleMixin) unsafe.allocateInstance(UninitTarget.class);
		Method fastClear = PreparedFrameListRecycleMixin.class.getDeclaredMethod(
			"ephemera$fastClearSteadyIdentityMap", Map.class);
		fastClear.setAccessible(true);

		// Warm up JIT + verify behavior on steady non-empty pass (returns empty collection -> skips clearGroups iterator)
		for (int i = 0; i < 200; i++) {
			l1.add(k1);
			l2.add(k2);
			java.util.Collection<?> rem = (java.util.Collection<?>) fastClear.invoke(instance, map);
			assertTrue(rem.isEmpty());
			assertTrue(l1.isEmpty());
			assertTrue(l2.isEmpty());
		}

		var bean = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
		long tid = Thread.currentThread().threadId();
		l1.add(k1);
		l2.add(k2);
		// Invoke directly without reflective Object[] varargs boxing by reusing a pre-allocated single-arg array.
		Object[] args = new Object[]{map};
		long before = bean.getThreadAllocatedBytes(tid);
		for (int i = 0; i < 1000; i++) {
			l1.add(k1);
			l2.add(k2);
			java.util.Collection<?> rem = (java.util.Collection<?>) fastClear.invoke(instance, args);
			assertTrue(rem.isEmpty());
		}
		long alloc = bean.getThreadAllocatedBytes(tid) - before;
		assertEquals(0L, alloc, "IdentityHashMap.forEach steady path must allocate zero bytes (no ValueIterator)");
		assertEquals(2, map.size());

		// When a list IS empty, fastClear falls back to returning map.values() so clearGroups removes and recycles it.
		l1.add(k1);
		// l2 remains empty
		java.util.Collection<?> fallback = (java.util.Collection<?>) fastClear.invoke(instance, map);
		assertEquals(2, fallback.size());
		assertTrue(recycleDropped(map, vanillaClearPredicate()));
		assertEquals(1, map.size());
		assertSame(l1, map.get(k1));
		assertEquals(1, pooledCount());
	}

	@Test
	void closedGateRunsVanillaPaths() throws Exception {
		Object key = new Object();
		ArrayList<Object> parked = new ArrayList<>();
		assertTrue(RenderThreadListPool.recycle(parked));
		poolHook("setFeatureGroupGate", int.class).invoke(null, 0);

		Map<Object, Object> map = new IdentityHashMap<>();
		ArrayList<Object> fromFactory = new ArrayList<>();
		assertSame(fromFactory, getOrBorrow(map, key, k -> fromFactory));
		assertNotSame(parked, map.get(key));

		Map<Object, List<Object>> groups = new IdentityHashMap<>();
		groups.put(key, new ArrayList<>());
		assertTrue(recycleDropped(groups, vanillaClearPredicate()));
		assertTrue(groups.isEmpty());
		assertEquals(1, pooledCount(), "closed gate must not park");
	}
}
