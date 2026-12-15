package com.ephemera.render.terrain.vulkan;

import java.util.Arrays;

/** Reused by the render thread. Rejected frames must leave the previous GPU values intact. */
public final class MeshVisibilityBatch {
	private VulkanMeshSectionHandle[] handles = new VulkanMeshSectionHandle[128];
	private float[] values = new float[128];
	private int size;

	public void clear() {
		int n = size;
		if (n == 0) return;
		for (int i = 0; i < n; i++) {
			handles[i].visibilityIndex = -1;
			handles[i] = null;
		}
		size = 0;
	}

	public void add(VulkanMeshSectionHandle handle, float visibility) {
		// Settled sections have visibilityIndex == -1, skipping handles[0] cache misses when other sections are fading.
		int index = handle.visibilityIndex;
		if (index >= 0 && index < size && handles[index] == handle) {
			values[index] = visibility;
			return;
		}
		if (handle.lastVisibility == visibility) {
			return;
		}
		int n = size;
		if (n == handles.length) {
			handles = Arrays.copyOf(handles, n * 2);
			values = Arrays.copyOf(values, n * 2);
		}
		handle.visibilityIndex = n;
		handles[n] = handle;
		values[n] = visibility;
		size = n + 1;
	}

	int size() { return size; }
	int slot(int index) { return handles[index].slot; }
	float value(int index) { return values[index]; }

	void uploaded() {
		int n = size;
		for (int i = 0; i < n; i++) {
			VulkanMeshSectionHandle h = handles[i];
			h.lastVisibility = values[i];
			h.visibilityIndex = -1;
			handles[i] = null;
		}
		size = 0;
	}
}
