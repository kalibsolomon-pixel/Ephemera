package com.ephemera.engine.worldgen;

import com.ephemera.EphemeraCommon;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * Cached reflective constructors for the density-graph nodes whose classes are not referencable
 * from this package ({@code Mapped} and {@code ShiftedNoise} are protected nesteds of
 * {@code DensityFunctions}; {@code MulOrAdd}, {@code FindTopSurface} and {@code IntervalSelect}
 * are package-private with private constructors). Each handle replicates the exact vanilla
 * {@code mapChildren} reconstruction expression — see the disassembled bodies in the single-visit
 * identity mixins. A null handle means the reflection setup failed; callers then return without
 * injecting, which is plain vanilla single-visit behavior (the correct failure mode).
 *
 * <p>Handles are adapted once via {@code asType} to the exact call-site erased parameter and return
 * types (widening only inaccessible nested classes to {@code Object}) so every call site executes
 * via {@link MethodHandle#invokeExact} with zero dynamic {@code asType} adaptation, zero boxing,
 * and zero varargs {@code Object[]} allocation on worldgen workers.
 */
public final class DensityGraphReconstruction {
	private static final Class<?> MAPPED = forName("net.minecraft.world.level.levelgen.DensityFunctions$Mapped");
	private static final Class<?> MAPPED_TYPE = forName("net.minecraft.world.level.levelgen.DensityFunctions$Mapped$Type");
	private static final Class<?> SHIFTED_NOISE = forName("net.minecraft.world.level.levelgen.DensityFunctions$ShiftedNoise");
	private static final Class<?> MUL_OR_ADD = forName("net.minecraft.world.level.levelgen.DensityFunctions$MulOrAdd");
	private static final Class<?> MUL_OR_ADD_TYPE = forName("net.minecraft.world.level.levelgen.DensityFunctions$MulOrAdd$Type");
	private static final Class<?> FIND_TOP_SURFACE = forName("net.minecraft.world.level.levelgen.DensityFunctions$FindTopSurface");
	private static final Class<?> INTERVAL_SELECT = forName("net.minecraft.world.level.levelgen.DensityFunctions$IntervalSelect");
	private static final Class<?> MARKER = forName("net.minecraft.world.level.levelgen.DensityFunctions$Marker");
	private static final Class<?> MARKER_TYPE = forName("net.minecraft.world.level.levelgen.DensityFunctions$Marker$Type");

	/** Adapts a handle once to the exact call-site {@code invokeExact} signature. */
	private static MethodHandle widen(MethodHandle handle, Class<?> returnType, Class<?>... parameters) {
		if (handle == null) {
			return null;
		}
		try {
			return handle.asType(MethodType.methodType(returnType, parameters));
		} catch (Throwable t) {
			return null;
		}
	}

	/** {@code Mapped.create(Mapped$Type, DensityFunction)} — vanilla's own reconstruction factory. */
	private static final MethodHandle MAPPED_CREATE = widen(staticMethod(MAPPED, "create", MAPPED_TYPE, DensityFunction.class),
		DensityFunction.class, Object.class, DensityFunction.class);
	/** {@code Mapped.type} field getter (the field's type is not referencable here). */
	private static final MethodHandle MAPPED_TYPE_GETTER = widen(fieldGetter(MAPPED, "type"), Object.class, Object.class);
	/** {@code new ShiftedNoise(DF, DF, DF, double, double, NoiseHolder)}. */
	private static final MethodHandle SHIFTED_NOISE_CTOR = widen(ctor(SHIFTED_NOISE,
		DensityFunction.class, DensityFunction.class, DensityFunction.class,
		double.class, double.class, DensityFunction.NoiseHolder.class),
		DensityFunction.class, DensityFunction.class, DensityFunction.class, DensityFunction.class,
		double.class, double.class, DensityFunction.NoiseHolder.class);
	/** {@code new MulOrAdd(MulOrAdd$Type, DF, double minValue, double maxValue, double argument)}. */
	private static final MethodHandle MUL_OR_ADD_CTOR = widen(ctor(MUL_OR_ADD,
		MUL_OR_ADD_TYPE, DensityFunction.class, double.class, double.class, double.class),
		DensityFunction.class, Object.class, DensityFunction.class, double.class, double.class, double.class);
	/** {@code MulOrAdd.specificType} field getter. */
	private static final MethodHandle MUL_OR_ADD_TYPE_GETTER = widen(fieldGetter(MUL_OR_ADD, "specificType"), Object.class, Object.class);
	/** {@code MulOrAdd$Type.ADD} enum constant for vanilla range-bound recomputation. */
	private static final Object MUL_OR_ADD_TYPE_ADD = staticField(MUL_OR_ADD_TYPE, "ADD");
	/** {@code new FindTopSurface(DF, DF, int lowerBound, int cellHeight)}. */
	private static final MethodHandle FIND_TOP_SURFACE_CTOR = widen(ctor(FIND_TOP_SURFACE,
		DensityFunction.class, DensityFunction.class, int.class, int.class),
		DensityFunction.class, DensityFunction.class, DensityFunction.class, int.class, int.class);
	/** {@code new IntervalSelect(DF, DoubleList, List<DF>)}. */
	private static final MethodHandle INTERVAL_SELECT_CTOR = widen(ctor(INTERVAL_SELECT,
		DensityFunction.class, DoubleList.class, List.class),
		DensityFunction.class, DensityFunction.class, DoubleList.class, List.class);
	/** {@code new Marker(Marker$Type, DensityFunction)}. */
	private static final MethodHandle MARKER_CTOR = widen(ctor(MARKER,
		MARKER_TYPE, DensityFunction.class),
		DensityFunction.class, Object.class, DensityFunction.class);
	/** {@code Marker.type} field getter. */
	private static final MethodHandle MARKER_TYPE_GETTER = widen(fieldGetter(MARKER, "type"), Object.class, Object.class);

	static {
		if (!mappedReady() || !shiftedNoiseReady() || !mulOrAddReady()
				|| !findTopSurfaceReady() || !intervalSelectReady() || !markerReady()) {
			EphemeraCommon.LOGGER.warn(
				"DensityGraphReconstruction partially unavailable (mapped={}, shiftedNoise={}, mulOrAdd={}, findTopSurface={}, intervalSelect={}, marker={})",
				mappedReady(), shiftedNoiseReady(), mulOrAddReady(), findTopSurfaceReady(), intervalSelectReady(), markerReady());
		}
	}

	private DensityGraphReconstruction() {}

	public static boolean mappedReady() {
		return MAPPED_CREATE != null && MAPPED_TYPE_GETTER != null;
	}

	public static boolean shiftedNoiseReady() {
		return SHIFTED_NOISE_CTOR != null;
	}

	public static boolean mulOrAddReady() {
		return MUL_OR_ADD_CTOR != null && MUL_OR_ADD_TYPE_GETTER != null && MUL_OR_ADD_TYPE_ADD != null;
	}

	public static boolean findTopSurfaceReady() {
		return FIND_TOP_SURFACE_CTOR != null;
	}

	public static boolean intervalSelectReady() {
		return INTERVAL_SELECT_CTOR != null;
	}

	public static boolean markerReady() {
		return MARKER_CTOR != null && MARKER_TYPE_GETTER != null;
	}

	/** {@code Mapped.create(node.type(), mappedInput)} for a reconstructed child. */
	public static DensityFunction mapped(Object originalNode, DensityFunction mappedInput) {
		try {
			Object type = (Object) MAPPED_TYPE_GETTER.invokeExact(originalNode);
			if (type == null) {
				return null;
			}
			return (DensityFunction) MAPPED_CREATE.invokeExact(type, mappedInput);
		} catch (Throwable ignored) {
			return null;
		}
	}

	public static DensityFunction shiftedNoise(
			DensityFunction shiftX, DensityFunction shiftY, DensityFunction shiftZ,
			double xzScale, double yScale, DensityFunction.NoiseHolder noise) {
		try {
			return (DensityFunction) SHIFTED_NOISE_CTOR.invokeExact(shiftX, shiftY, shiftZ, xzScale, yScale, noise);
		} catch (Throwable ignored) {
			return null;
		}
	}

	/**
	 * Reconstructs {@code MulOrAdd} with vanilla's exact transformed range bounds:
	 * {@code ADD -> (min + arg, max + arg)}, {@code MUL (arg >= 0) -> (min * arg, max * arg)},
	 * {@code MUL (arg < 0) -> (max * arg, min * arg)}.
	 */
	public static DensityFunction mulOrAdd(Object originalNode, DensityFunction mappedInput, double argument) {
		try {
			Object type = (Object) MUL_OR_ADD_TYPE_GETTER.invokeExact(originalNode);
			if (type == null) {
				return null;
			}
			double inMin = mappedInput.minValue();
			double inMax = mappedInput.maxValue();
			double outMin;
			double outMax;
			if (type == MUL_OR_ADD_TYPE_ADD) {
				outMin = inMin + argument;
				outMax = inMax + argument;
			} else if (argument >= 0.0) {
				outMin = inMin * argument;
				outMax = inMax * argument;
			} else {
				outMin = inMax * argument;
				outMax = inMin * argument;
			}
			return (DensityFunction) MUL_OR_ADD_CTOR.invokeExact(
				type, mappedInput, outMin, outMax, argument);
		} catch (Throwable ignored) {
			return null;
		}
	}

	public static DensityFunction findTopSurface(
			DensityFunction density, DensityFunction upperBound, int lowerBound, int cellHeight) {
		try {
			return (DensityFunction) FIND_TOP_SURFACE_CTOR.invokeExact(density, upperBound, lowerBound, cellHeight);
		} catch (Throwable ignored) {
			return null;
		}
	}

	public static DensityFunction intervalSelect(
			DensityFunction input, DoubleList thresholds, List<DensityFunction> functions) {
		try {
			return (DensityFunction) INTERVAL_SELECT_CTOR.invokeExact(input, thresholds, functions);
		} catch (Throwable ignored) {
			return null;
		}
	}

	/** {@code new Marker(node.type(), mappedWrapped)} for a reconstructed child. */
	public static DensityFunction marker(Object originalNode, DensityFunction mappedWrapped) {
		try {
			Object type = (Object) MARKER_TYPE_GETTER.invokeExact(originalNode);
			if (type == null) {
				return null;
			}
			return (DensityFunction) MARKER_CTOR.invokeExact(type, mappedWrapped);
		} catch (Throwable ignored) {
			return null;
		}
	}

	/** Cold-path visitor returning an already-mapped child without double-visiting the caller's visitor. */
	public static DensityFunction.Visitor constantVisitor(DensityFunction mapped) {
		return ignored -> mapped;
	}

	private static Class<?> forName(String name) {
		try {
			return Class.forName(name, false, DensityGraphReconstruction.class.getClassLoader());
		} catch (Throwable t) {
			EphemeraCommon.LOGGER.warn("DensityGraphReconstruction.forName({}) failed: {}", name, t.toString());
			return null;
		}
	}

	private static MethodHandle staticMethod(Class<?> owner, String name, Class<?>... parameters) {
		if (owner == null) {
			return null;
		}
		try {
			Method method = owner.getDeclaredMethod(name, parameters);
			method.setAccessible(true);
			return MethodHandles.lookup().unreflect(method);
		} catch (Throwable t) {
			EphemeraCommon.LOGGER.warn("DensityGraphReconstruction.staticMethod({}.{}) failed: {}", owner.getSimpleName(), name, t.toString());
			return null;
		}
	}

	private static MethodHandle ctor(Class<?> owner, Class<?>... parameters) {
		if (owner == null) {
			return null;
		}
		try {
			Constructor<?> constructor = owner.getDeclaredConstructor(parameters);
			constructor.setAccessible(true);
			return MethodHandles.lookup().unreflectConstructor(constructor);
		} catch (Throwable t) {
			EphemeraCommon.LOGGER.warn("DensityGraphReconstruction.ctor({}) failed: {}", owner.getSimpleName(), t.toString());
			return null;
		}
	}

	private static MethodHandle fieldGetter(Class<?> owner, String name) {
		if (owner == null) {
			return null;
		}
		try {
			Field field = owner.getDeclaredField(name);
			field.setAccessible(true);
			return MethodHandles.lookup().unreflectGetter(field);
		} catch (Throwable t) {
			EphemeraCommon.LOGGER.warn("DensityGraphReconstruction.fieldGetter({}.{}) failed: {}", owner.getSimpleName(), name, t.toString());
			return null;
		}
	}

	private static Object staticField(Class<?> owner, String name) {
		if (owner == null) {
			return null;
		}
		try {
			Field field = owner.getDeclaredField(name);
			field.setAccessible(true);
			return field.get(null);
		} catch (Throwable t) {
			EphemeraCommon.LOGGER.warn("DensityGraphReconstruction.staticField({}.{}) failed: {}", owner.getSimpleName(), name, t.toString());
			return null;
		}
	}
}
