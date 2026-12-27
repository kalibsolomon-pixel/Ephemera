package com.ephemera.core.pacing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Render-thread only. A crashed auto trial must not repeat on the next launch. */
public final class VulkanTrialGuard {
	private Path owned;
	private String token;

	public static String markerName(int device, int driver) {
		return "ephemera-vk-auto-v1-" + Integer.toHexString(device) + "-" + Integer.toHexString(driver) + ".pending";
	}

	public boolean arm(Path config, int device, int driver) {
		Path file = config.resolve(markerName(device, driver));
		if (owned != null) return owned.equals(file); // Surface recreation within this trial.
		try {
			token = ProcessHandle.current().pid() + "-" + System.nanoTime();
			Files.writeString(file, token, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
			owned = file;
			return true;
		} catch (IOException | SecurityException unavailable) {
			return false;
		}
	}

	public void finish(boolean clean) {
		Path file = owned;
		owned = null;
		if (file == null || !clean) return;
		try {
			if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == token.length()
					&& token.equals(Files.readString(file))) Files.deleteIfExists(file);
		} catch (IOException | SecurityException unavailable) {
			// Keep native presentation next time if ownership cannot be established.
		}
	}
}
