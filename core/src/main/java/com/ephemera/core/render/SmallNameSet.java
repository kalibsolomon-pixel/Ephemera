package com.ephemera.core.render;

import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Bit set for common 26.2 GL bindings. Unknown names (including null) retain Set semantics. */
public final class SmallNameSet extends AbstractSet<String> implements BiConsumer<String, Object> {
	private static final String[] NAMES = {
		"Sampler0", "Sampler1", "Sampler2", "Projection", "DynamicTransforms", "Fog", "Globals",
		"Lighting", "ChunkSection", "CloudFaces", "EphemeraInstanceInfo", "EphemeraInstances",
		"EphemeraParticleInfo", "EphemeraParticleRecords", "EphemeraParticleIndices", "Sampler3",
		"Sampler4", "Sampler5", "Sampler6", "Sampler7", "Lightmap", "ColorModulator", "ScreenSize",
		"ModelViewMat", "ProjMat", "TextureMat", "GameTime", "InSampler", "OutSampler", "BlurConfig",
		"BitsConfig", "BlitConfig", "BlurSampler", "CloudInfo", "CloudsDepthSampler",
		"CloudsSampler", "ColorConfig", "CurrentSprite", "DissolveMaskSampler", "InvertConfig",
		"ItemEntityDepthSampler", "ItemEntitySampler", "LightmapInfo", "MainDepthSampler", "MainSampler",
		"NextSprite", "ParticlesDepthSampler", "ParticlesSampler", "RotScaleConfig", "SamplerInfo",
		"SpiderConfig", "Sprite", "SpriteAnimationInfo", "TranslucentDepthSampler", "TranslucentSampler",
		"WeatherDepthSampler", "WeatherSampler"
	};
	private static final Object2LongOpenHashMap<String> BITS = new Object2LongOpenHashMap<>(NAMES.length);
	static {
		if (NAMES.length > Long.SIZE) throw new AssertionError("Too many GL binding bits");
		for (int i = 0; i < NAMES.length; i++) {
			if (BITS.put(NAMES[i], 1L << i) != 0) throw new AssertionError(NAMES[i]);
		}
	}

	private long mask;
	private ObjectOpenHashSet<String> overflow;

	public SmallNameSet(int initialCapacity) {}

	/** Zero means the name needs the overflow set. Equality works for non-interned names too. */
	public static long bit(String name) {
		return BITS.getLong(name);
	}

	/** Unknown dirty names conservatively require a full program walk. */
	public boolean mayIntersect(long bits) {
		return (mask & bits) != 0 || (overflow != null && !overflow.isEmpty());
	}

	public void addMask(long bits) {
		mask |= bits & (-1L >>> (Long.SIZE - NAMES.length));
	}

	@Override
	public int size() {
		return Long.bitCount(mask) + (overflow == null ? 0 : overflow.size());
	}

	@Override
	public boolean isEmpty() {
		return mask == 0 && (overflow == null || overflow.isEmpty());
	}

	@Override
	public boolean contains(Object value) {
		if (value != null && !(value instanceof String)) return false;
		long bit = bit((String) value);
		return bit != 0 ? (mask & bit) != 0 : overflow != null && overflow.contains(value);
	}

	@Override
	public boolean add(String name) {
		long bit = bit(name);
		if (bit == 0) {
			if (overflow == null) overflow = new ObjectOpenHashSet<>(4);
			return overflow.add(name);
		}
		long old = mask;
		mask |= bit;
		return mask != old;
	}

	@Override
	public void accept(String key, Object ignoredValue) {
		add(key);
	}

	@Override
	public boolean remove(Object value) {
		if (value != null && !(value instanceof String)) return false;
		long bit = bit((String) value);
		if (bit == 0) return overflow != null && overflow.remove(value);
		long old = mask;
		mask &= ~bit;
		return mask != old;
	}

	@Override
	public void clear() {
		mask = 0;
		if (overflow != null) overflow.clear();
	}

	@Override
	public void forEach(Consumer<? super String> action) {
		Objects.requireNonNull(action);
		for (long left = mask; left != 0; left &= left - 1) {
			action.accept(NAMES[Long.numberOfTrailingZeros(left)]);
		}
		if (overflow != null) overflow.forEach(action);
	}

	@Override
	public Iterator<String> iterator() {
		return new Iterator<>() {
			private long remaining = mask;
			private long lastBit;
			private final Iterator<String> other = overflow == null ? Collections.emptyIterator() : overflow.iterator();

			@Override
			public boolean hasNext() {
				return remaining != 0 || other.hasNext();
			}

			@Override
			public String next() {
				if (remaining == 0) {
					if (!other.hasNext()) throw new NoSuchElementException();
					lastBit = 0;
					return other.next();
				}
				lastBit = Long.lowestOneBit(remaining);
				remaining ^= lastBit;
				return NAMES[Long.numberOfTrailingZeros(lastBit)];
			}

			@Override
			public void remove() {
				if (lastBit == 0) {
					other.remove();
				} else {
					mask &= ~lastBit;
					lastBit = 0;
				}
			}
		};
	}
}
