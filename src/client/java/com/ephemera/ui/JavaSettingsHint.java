package com.ephemera.ui;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.diagnostics.JavaSettingsAdvice;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.system.Platform;
import org.lwjgl.system.windows.WindowsLibrary;

/** Offers smoother Java arguments: once over the title screen, then from Engine settings. */
public final class JavaSettingsHint {
	private static final String ARGUMENTS = findArguments();
	private static final boolean AURORA_LAUNCHER =
		"AuroraLauncher".equals(System.getProperty("minecraft.launcher.brand"));

	private JavaSettingsHint() {}

	/** Whether the player should copy other Java arguments. Aurora Launcher picks them itself in Performance mode. */
	static boolean available() {
		return ARGUMENTS != null;
	}

	static void review(SettingRow.Host host) {
		var rows = new java.util.ArrayList<SettingRow>();
		rows.add(new SettingRow.Note(Component.translatable(AURORA_LAUNCHER
			? "ephemera.javaHint.message.aurora" : "ephemera.javaHint.message")));
		if (canCopy()) {
			rows.add(new SettingRow.Note(Component.literal(ARGUMENTS)));
			rows.add(new SettingRow.Action("copyJavaSettings", h -> copy())
				.withFeedback("ephemera.action.copyJavaSettings.copied", 2000L));
		}
		host.details(rows);
	}

	static boolean canCopy() {
		return ARGUMENTS != null && !AURORA_LAUNCHER;
	}

	static void copy() {
		Minecraft minecraft = Minecraft.getInstance();
		minecraft.keyboardHandler.setClipboard(ARGUMENTS);
	}

	/** Shows the hint over the title screen the first time it applies, and never again. */
	public static void showOnce(Screen title) {
		if (ARGUMENTS == null || EphemeraCommon.config().javaSettingsHintShown) {
			return;
		}
		EphemeraCommon.config().javaSettingsHintShown = true;
		EphemeraCommon.saveConfig();
		Minecraft minecraft = Minecraft.getInstance();
		if (AURORA_LAUNCHER) {
			minecraft.gui.setScreen(new AlertScreen(() -> minecraft.gui.setScreen(title),
				Component.translatable("ephemera.javaHint.title"), Component.translatable("ephemera.javaHint.message.aurora")));
			return;
		}
		minecraft.gui.setScreen(new ConfirmScreen(accepted -> {
			if (accepted) {
				copy();
			}
			minecraft.gui.setScreen(title);
		}, Component.translatable("ephemera.javaHint.title"), Component.translatable("ephemera.javaHint.message"),
			Component.translatable("ephemera.javaHint.copy"), Component.translatable("ephemera.javaHint.later")));
	}

	private static String findArguments() {
		String arguments = JavaSettingsAdvice.forThisJvm();
		return arguments != null && windowsSupportsZgc() ? arguments : null;
	}

	/** ZGC needs Windows 10 1803 or newer. Java exits at startup without these functions. */
	private static boolean windowsSupportsZgc() {
		if (Platform.get() != Platform.WINDOWS) {
			return true;
		}
		try {
			WindowsLibrary kernel = new WindowsLibrary("KernelBase");
			try {
				return kernel.getFunctionAddress("VirtualAlloc2") != 0L && kernel.getFunctionAddress("MapViewOfFile3") != 0L;
			} finally {
				kernel.free();
			}
		} catch (RuntimeException | LinkageError e) {
			return false;
		}
	}
}
