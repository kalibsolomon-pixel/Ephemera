package com.ephemera.core.terrain;

import java.util.Arrays;

/**
 * Pure-Java O(1) segregated-list coalescing range allocator for persistent GPU meshlet/quad
 * storage buffers.
 *
 * <p>Allocations are returned as packed {@code long} handles ({@code (offset << 32) | count})
 * with zero per-allocation heap objects. Free blocks are indexed by:
 * <ul>
 *   <li>a two-level bitmapped segregated free-list array (TLSF-style, 8 second-level bins per
 *       power-of-two size class) for O(1) tight-fit allocation;</li>
 *   <li>two open-addressed primitive hash tables ({@code byStart} and {@code byEnd}) mapping
 *       block start/end offsets to node indices for O(1) immediate boundary coalescing on
 *       {@link #free(long)} and {@link #grow(int)}.</li>
 * </ul>
 */
public final class MeshletSlabAllocator {
	public static final long INVALID = -1L;

	private static final int SL_BITS = 3;
	private static final int SL_COUNT = 1 << SL_BITS; // 8 sub-bins per power-of-two
	private static final int FL_COUNT = 31;           // covers sizes 1 .. Integer.MAX_VALUE
	private static final int BIN_COUNT = FL_COUNT * SL_COUNT;
	private static final int MAX_SAME_BIN_PROBES = 6;
	private static final int EMPTY_KEY = -1;

	private int capacity;
	private int used;
	private int freeCount;

	// Node pool (only free blocks occupy nodes; recycled via nodeFreeHead singly-linked list).
	private int[] nodeOffset;
	private int[] nodeSize;
	private int[] nodePrev;
	private int[] nodeNext;
	private int[] nodeBin;
	private int nodeAllocated;
	private int nodeFreeHead;

	// Two-level segregated free lists.
	private int flBitmap;
	private final int[] slBitmap = new int[FL_COUNT];
	private final int[] binHead = new int[BIN_COUNT];

	// O(1) boundary lookup tables: startOffset -> nodeIdx, endOffset -> nodeIdx.
	private int[] startKeys;
	private int[] startVals;
	private int[] endKeys;
	private int[] endVals;
	private int tableMask;
	private int tableSize;

	public MeshletSlabAllocator(int initialCapacity) {
		if (initialCapacity <= 0) {
			throw new IllegalArgumentException("initialCapacity must be > 0");
		}
		this.capacity = initialCapacity;
		initStorage(64);
		insertFreeBlock(0, initialCapacity);
	}

	public static int offsetOf(long handle) {
		return (int) (handle >>> 32);
	}

	public static int countOf(long handle) {
		return (int) handle;
	}

	public static long pack(int offset, int count) {
		return ((long) offset << 32) | (count & 0xFFFFFFFFL);
	}

	public int capacity() {
		return capacity;
	}

	public int used() {
		return used;
	}

	public int freeBlockCount() {
		return freeCount;
	}

	/** Allocates a contiguous range of {@code count} elements in O(1), or returns {@link #INVALID} if full. */
	public long alloc(int count) {
		if (count <= 0) {
			throw new IllegalArgumentException("count must be > 0");
		}
		if (freeCount == 0 || count > capacity - used) {
			return INVALID;
		}
		int fl = firstLevel(count);
		int sl = secondLevel(count, fl);
		int chosen = -1;

		// 1. Check the exact bin with bounded probing for a tight fit (blocks in the same bin can
		//    be slightly smaller than count due to linear subdivision).
		int exactBin = (fl << SL_BITS) | sl;
		if ((slBitmap[fl] & (1 << sl)) != 0) {
			int cur = binHead[exactBin];
			int best = -1;
			int bestSize = Integer.MAX_VALUE;
			for (int probes = 0; cur >= 0 && probes < MAX_SAME_BIN_PROBES; probes++, cur = nodeNext[cur]) {
				int sz = nodeSize[cur];
				if (sz >= count && sz < bestSize) {
					best = cur;
					bestSize = sz;
					if (sz == count) {
						break;
					}
				}
			}
			chosen = best;
		}

		// 2. Otherwise jump directly in O(1) to the smallest non-empty bin guaranteed >= count.
		if (chosen < 0) {
			int nextBin = findNextNonEmptyBin(fl, sl);
			if (nextBin < 0) {
				// Last resort: if exact bin had > MAX_SAME_BIN_PROBES entries, finish scanning it.
				if ((slBitmap[fl] & (1 << sl)) != 0) {
					for (int cur = binHead[exactBin]; cur >= 0; cur = nodeNext[cur]) {
						if (nodeSize[cur] >= count) {
							chosen = cur;
							break;
						}
					}
				}
				if (chosen < 0) {
					return INVALID;
				}
			} else {
				chosen = binHead[nextBin];
			}
		}

		int offset = nodeOffset[chosen];
		int blockSize = nodeSize[chosen];
		removeFreeNode(chosen);
		if (blockSize > count) {
			insertFreeBlock(offset + count, blockSize - count);
		}
		used += count;
		return pack(offset, count);
	}

	/** Releases a previously allocated handle and coalesces with adjacent free blocks in O(1). */
	public void free(long handle) {
		if (handle == INVALID) {
			return;
		}
		int offset = offsetOf(handle);
		int count = countOf(handle);
		if (count <= 0 || offset < 0 || count > capacity - offset) {
			throw new IllegalArgumentException("Invalid slab handle: offset=" + offset + ", count=" + count);
		}
		used -= count;
		insertAndCoalesce(offset, count);
	}

	/** Extends capacity to {@code newCapacity} (must be strictly larger); existing handles remain valid. */
	public void grow(int newCapacity) {
		if (newCapacity <= capacity) {
			throw new IllegalArgumentException("newCapacity must exceed " + capacity);
		}
		int added = newCapacity - capacity;
		int oldCap = capacity;
		capacity = newCapacity;
		insertAndCoalesce(oldCap, added);
	}

	/** Resets all allocations, returning the entire capacity to a single free block. */
	public void clear() {
		used = 0;
		freeCount = 0;
		flBitmap = 0;
		Arrays.fill(slBitmap, 0);
		Arrays.fill(binHead, -1);
		nodeAllocated = 0;
		nodeFreeHead = -1;
		Arrays.fill(startKeys, EMPTY_KEY);
		Arrays.fill(endKeys, EMPTY_KEY);
		tableSize = 0;
		insertFreeBlock(0, capacity);
	}

	private void initStorage(int initialNodes) {
		nodeOffset = new int[initialNodes];
		nodeSize = new int[initialNodes];
		nodePrev = new int[initialNodes];
		nodeNext = new int[initialNodes];
		nodeBin = new int[initialNodes];
		nodeAllocated = 0;
		nodeFreeHead = -1;
		flBitmap = 0;
		Arrays.fill(slBitmap, 0);
		Arrays.fill(binHead, -1);

		int cap = 256;
		startKeys = new int[cap];
		startVals = new int[cap];
		endKeys = new int[cap];
		endVals = new int[cap];
		Arrays.fill(startKeys, EMPTY_KEY);
		Arrays.fill(endKeys, EMPTY_KEY);
		tableMask = cap - 1;
		tableSize = 0;
	}

	private void insertAndCoalesce(int offset, int count) {
		int mergedOffset = offset;
		int mergedSize = count;

		int prevNode = tableGet(endKeys, endVals, mergedOffset);
		if (prevNode >= 0) {
			mergedOffset = nodeOffset[prevNode];
			mergedSize += nodeSize[prevNode];
			removeFreeNode(prevNode);
		}
		int nextEnd = mergedOffset + mergedSize;
		int nextNode = nextEnd < capacity ? tableGet(startKeys, startVals, nextEnd) : -1;
		if (nextNode >= 0) {
			mergedSize += nodeSize[nextNode];
			removeFreeNode(nextNode);
		}
		insertFreeBlock(mergedOffset, mergedSize);
	}

	private void insertFreeBlock(int offset, int size) {
		int node = allocNode();
		int fl = firstLevel(size);
		int sl = secondLevel(size, fl);
		int bin = (fl << SL_BITS) | sl;

		nodeOffset[node] = offset;
		nodeSize[node] = size;
		nodeBin[node] = bin;

		int oldHead = binHead[bin];
		nodePrev[node] = -1;
		nodeNext[node] = oldHead;
		if (oldHead >= 0) {
			nodePrev[oldHead] = node;
		}
		binHead[bin] = node;
		slBitmap[fl] |= 1 << sl;
		flBitmap |= 1 << fl;

		freeCount++;
		ensureTableCapacity(tableSize + 1);
		tablePut(startKeys, startVals, offset, node);
		tablePut(endKeys, endVals, offset + size, node);
		tableSize++;
	}

	private void removeFreeNode(int node) {
		int offset = nodeOffset[node];
		int size = nodeSize[node];
		int bin = nodeBin[node];
		int prev = nodePrev[node];
		int next = nodeNext[node];

		if (prev >= 0) {
			nodeNext[prev] = next;
		} else {
			binHead[bin] = next;
			if (next < 0) {
				int fl = bin >>> SL_BITS;
				int sl = bin & (SL_COUNT - 1);
				int updatedSl = slBitmap[fl] & ~(1 << sl);
				slBitmap[fl] = updatedSl;
				if (updatedSl == 0) {
					flBitmap &= ~(1 << fl);
				}
			}
		}
		if (next >= 0) {
			nodePrev[next] = prev;
		}

		tableRemove(startKeys, startVals, offset);
		tableRemove(endKeys, endVals, offset + size);
		tableSize--;
		freeCount--;
		recycleNode(node);
	}

	private int findNextNonEmptyBin(int fl, int sl) {
		// Higher sub-bins in the same first-level class (strictly larger than any size in (fl, sl)).
		if (sl + 1 < SL_COUNT) {
			int higherSl = slBitmap[fl] & (~0 << (sl + 1));
			if (higherSl != 0) {
				return (fl << SL_BITS) | Integer.numberOfTrailingZeros(higherSl);
			}
		}
		// Any higher first-level class.
		if (fl + 1 < FL_COUNT) {
			int higherFl = flBitmap & (~0 << (fl + 1));
			if (higherFl != 0) {
				int nextFl = Integer.numberOfTrailingZeros(higherFl);
				int nextSl = Integer.numberOfTrailingZeros(slBitmap[nextFl]);
				return (nextFl << SL_BITS) | nextSl;
			}
		}
		return -1;
	}

	private static int firstLevel(int size) {
		return 31 - Integer.numberOfLeadingZeros(size);
	}

	private static int secondLevel(int size, int fl) {
		if (fl <= SL_BITS) {
			return size - (1 << fl);
		}
		return (size >>> (fl - SL_BITS)) & (SL_COUNT - 1);
	}

	private int allocNode() {
		int head = nodeFreeHead;
		if (head >= 0) {
			nodeFreeHead = nodeNext[head];
			return head;
		}
		int idx = nodeAllocated;
		if (idx == nodeOffset.length) {
			int nextLen = idx * 2;
			nodeOffset = Arrays.copyOf(nodeOffset, nextLen);
			nodeSize = Arrays.copyOf(nodeSize, nextLen);
			nodePrev = Arrays.copyOf(nodePrev, nextLen);
			nodeNext = Arrays.copyOf(nodeNext, nextLen);
			nodeBin = Arrays.copyOf(nodeBin, nextLen);
		}
		nodeAllocated = idx + 1;
		return idx;
	}

	private void recycleNode(int node) {
		nodeNext[node] = nodeFreeHead;
		nodeFreeHead = node;
	}

	private void ensureTableCapacity(int needed) {
		if (needed * 2 <= startKeys.length) {
			return;
		}
		int newCap = startKeys.length * 2;
		int newMask = newCap - 1;
		int[] newStartKeys = new int[newCap];
		int[] newStartVals = new int[newCap];
		int[] newEndKeys = new int[newCap];
		int[] newEndVals = new int[newCap];
		Arrays.fill(newStartKeys, EMPTY_KEY);
		Arrays.fill(newEndKeys, EMPTY_KEY);

		int[] oldStartKeys = startKeys;
		int[] oldStartVals = startVals;
		int[] oldEndKeys = endKeys;
		int[] oldEndVals = endVals;
		for (int i = 0; i < oldStartKeys.length; i++) {
			int sk = oldStartKeys[i];
			if (sk != EMPTY_KEY) {
				rehashPut(newStartKeys, newStartVals, newMask, sk, oldStartVals[i]);
			}
			int ek = oldEndKeys[i];
			if (ek != EMPTY_KEY) {
				rehashPut(newEndKeys, newEndVals, newMask, ek, oldEndVals[i]);
			}
		}
		startKeys = newStartKeys;
		startVals = newStartVals;
		endKeys = newEndKeys;
		endVals = newEndVals;
		tableMask = newMask;
	}

	private static void rehashPut(int[] keys, int[] vals, int mask, int key, int val) {
		int slot = mix(key) & mask;
		while (keys[slot] != EMPTY_KEY) {
			slot = (slot + 1) & mask;
		}
		keys[slot] = key;
		vals[slot] = val;
	}

	private void tablePut(int[] keys, int[] vals, int key, int val) {
		int mask = tableMask;
		int slot = mix(key) & mask;
		while (true) {
			int existing = keys[slot];
			if (existing == EMPTY_KEY || existing == key) {
				keys[slot] = key;
				vals[slot] = val;
				return;
			}
			slot = (slot + 1) & mask;
		}
	}

	private int tableGet(int[] keys, int[] vals, int key) {
		int mask = tableMask;
		int slot = mix(key) & mask;
		while (true) {
			int existing = keys[slot];
			if (existing == EMPTY_KEY) {
				return -1;
			}
			if (existing == key) {
				return vals[slot];
			}
			slot = (slot + 1) & mask;
		}
	}

	private void tableRemove(int[] keys, int[] vals, int key) {
		int mask = tableMask;
		int slot = mix(key) & mask;
		while (true) {
			int existing = keys[slot];
			if (existing == EMPTY_KEY) {
				return;
			}
			if (existing == key) {
				break;
			}
			slot = (slot + 1) & mask;
		}
		// Backward-shift deletion to keep probe chains intact with zero tombstones.
		int empty = slot;
		int cur = (empty + 1) & mask;
		while (true) {
			int k = keys[cur];
			if (k == EMPTY_KEY) {
				keys[empty] = EMPTY_KEY;
				return;
			}
			int ideal = mix(k) & mask;
			if (((cur - ideal) & mask) >= ((cur - empty) & mask)) {
				keys[empty] = k;
				vals[empty] = vals[cur];
				empty = cur;
			}
			cur = (cur + 1) & mask;
		}
	}

	private static int mix(int x) {
		x ^= x >>> 16;
		x *= 0x7feb352d;
		x ^= x >>> 15;
		x *= 0x846ca68b;
		x ^= x >>> 16;
		return x;
	}
}
