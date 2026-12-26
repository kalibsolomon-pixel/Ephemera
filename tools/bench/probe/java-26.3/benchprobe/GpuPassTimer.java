package benchprobe;

import java.util.Map;

/** GPU pass timing reads the backend of 26.2 only. */
public final class GpuPassTimer {
	public static final boolean ENABLED = false;

	private GpuPassTimer() {}

	public static void nextFrame() {}

	public static void endFrame() {}

	public static void reset() {}

	public static Map<String, Object> report() {
		return Map.of();
	}
}
