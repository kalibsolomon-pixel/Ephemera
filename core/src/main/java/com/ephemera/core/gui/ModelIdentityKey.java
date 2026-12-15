package com.ephemera.core.gui;

import java.util.List;

/**
 * Hash-caching stand-in for the model-identity {@code List} that {@code GuiItemAtlas},
 * {@code GuiRenderState} and the oversized-item renderers use as a map/set key. Equality and hash code are
 * exactly those of the wrapped list, but the list is walked once per change instead of on every lookup,
 * and a lookup with the very same key instance is an identity hit.
 * <p>
 * The key also carries one memo (an owner and the value resolved for it) so a caller can skip a map probe
 * when it asks the same owner again; {@link #elementAppended()} drops both the hash and the memo.
 */
public final class ModelIdentityKey {
	private final List<Object> elements;
	private int hash;
	private boolean hashed;
	private int version;
	private Object memoOwner;
	private Object memoValue;
	private ModelIdentityKey memoCanonicalOwner;
	private int memoCanonicalOwnerVersion;

	public ModelIdentityKey(List<Object> elements) {
		this.elements = elements;
	}

	public void elementAppended() {
		hashed = false;
		version++;
		memoOwner = null;
		memoValue = null;
		memoCanonicalOwner = null;
	}

	public int version() {
		return version;
	}

	/** @return the value remembered for {@code owner}, or null if the memo belongs to someone else */
	public Object memoFor(Object owner) {
		return memoOwner == owner ? memoValue : null;
	}

	public void remember(Object owner, Object value) {
		memoOwner = owner;
		memoValue = value;
		memoCanonicalOwner = null;
	}

	/**
	 * Records a distinct {@link ModelIdentityKey} already proven equal to this key as the slot's
	 * canonical owner, so repeated revalidation of duplicate stacks (e.g., 30 splash potions in a
	 * PvP inventory) succeeds via reference identity + version check instead of {@code List.equals}.
	 */
	public void rememberCanonicalOwner(ModelIdentityKey canonicalOwner) {
		memoCanonicalOwner = canonicalOwner;
		memoCanonicalOwnerVersion = canonicalOwner != null ? canonicalOwner.version : 0;
	}

	public boolean matchesCanonicalOwner(Object owner) {
		ModelIdentityKey cached = memoCanonicalOwner;
		return cached != null && cached == owner && cached.version == memoCanonicalOwnerVersion;
	}

	@Override
	public int hashCode() {
		if (!hashed) {
			hash = elements.hashCode();
			hashed = true;
		}
		return hash;
	}

	@Override
	public boolean equals(Object other) {
		if (this == other) {
			return true;
		}
		return other instanceof ModelIdentityKey key
			&& elements.size() == key.elements.size()
			&& hashCode() == key.hashCode()
			&& elements.equals(key.elements);
	}

	@Override
	public String toString() {
		return elements.toString();
	}
}
