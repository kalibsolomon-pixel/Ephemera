package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.tuning.PcProfile;
import com.ephemera.core.tuning.SetupRules;
import com.ephemera.core.tuning.SetupRules.Goal;
import com.ephemera.visuals.VisualsDiagnostics;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.TranslatableContents;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Sets every page up for one goal on this PC. It works on the rows the pages show, so it only touches
 * settings this Minecraft version has and no other mod has taken over.
 */
final class SetupTool {
	private static final int LISTED = 6;
	private static final long KEEP_NS = 250_000_000L;

	private final EphemeraConfig config;
	private final Supplier<List<SettingRow>> pages;
	private final PcProfile pc;
	private final int wantedFps;
	/** Frames per second when the page was opened. 0 when unknown, or no longer true. */
	private int fps;
	private Map<String, Binding<?>> bindings;
	private Goal shownGoal;
	private Component shown;
	private long shownAt;

	SetupTool(EphemeraConfig config, Supplier<List<SettingRow>> pages, PcProfile pc, int fps, int wantedFps) {
		this.config = config;
		this.pages = pages;
		this.pc = pc;
		this.fps = fps;
		this.wantedFps = wantedFps;
	}

	/** The rows at the top of Diagnostics. {@code pages} are the rows of all other pages. */
	static void add(List<SettingRow> rows, EphemeraConfig config, Supplier<List<SettingRow>> pages) {
		Minecraft minecraft = Minecraft.getInstance();
		int hz = SetupDevice.refreshRate();
		int target = VisualsDiagnostics.targetFps(minecraft);
		new SetupTool(config, pages, SetupDevice.profile(), minecraft.level == null ? 0 : minecraft.getFps(),
			target > 0 && hz > 0 ? Math.min(target, hz) : Math.max(target, hz)).addRows(rows);
	}

	void addRows(List<SettingRow> rows) {
		rows.add(new SettingRow.Header("ephemera.section.setup"));
		rows.add(new SettingRow.Stat("ephemera.stat.pc", () -> pc.graphics().isEmpty() ? text("ephemera.pc.unknown") : pc.graphics(), () -> colors.text)
			.hintWhen(() -> Component.translatable("ephemera.stat.pc.hint", pc.threads(), pc.heapMb(),
				Component.translatable("ephemera.pc." + pc.tier().name().toLowerCase(Locale.ROOT)))));
		rows.add(new SettingRow.Stat("ephemera.stat.setup", () -> text(current()), () -> colors.text));
		for (Goal goal : Goal.values()) {
			String id = "setup." + goal.name().toLowerCase(Locale.ROOT);
			rows.add(new SettingRow.Action(id, (row, host) -> row.flash(Component.translatable(apply(goal, host)
				? "ephemera.setup.applied" : "ephemera.setup.fits"), 3000L)).describedBy(() -> describe(goal)));
		}
	}

	/** The setup in place, or that the player has settings of their own. */
	private String current() {
		for (Goal goal : Goal.values()) {
			if (goal.name().equals(config.setupGoal) && SetupRules.plan(goal, pc, values(), config.setupLighter, false).changes().isEmpty()) {
				return "ephemera.setup." + goal.name().toLowerCase(Locale.ROOT);
			}
		}
		return "ephemera.setup.custom";
	}

	SetupRules.Plan plan(Goal goal) {
		return SetupRules.plan(goal, pc, values(), lighter(goal), SetupRules.tooSlow(fps, wantedFps));
	}

	private int lighter(Goal goal) {
		return goal.name().equals(config.setupGoal) ? config.setupLighter : 0;
	}

	/** One edit, so one Undo brings everything back. False when there was nothing to change. */
	boolean apply(Goal goal, SettingRow.Host host) {
		SetupRules.Plan plan = plan(goal);
		host.bulkEdit(() -> {
			plan.changes().forEach((key, value) -> set(host, bindings.get(key), value));
			// Repairing keeps the chosen setup.
			if (goal != Goal.REPAIR) {
				config.setupGoal = goal.name();
				config.setupLighter = plan.lighter();
			}
		});
		if (!plan.changes().isEmpty()) fps = 0;
		shown = null;
		return !plan.changes().isEmpty();
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static void set(SettingRow.Host host, Binding binding, Object value) {
		binding.set(value);
		host.changed(binding);
	}

	/** What the setup is for, then what it would change right now. */
	private Component describe(Goal goal) {
		long now = System.nanoTime();
		if (shown != null && shownGoal == goal && now - shownAt < KEEP_NS) return shown;
		SetupRules.Plan plan = plan(goal);
		Map<String, Object> changes = plan.changes();
		MutableComponent text = Component.translatable("ephemera.tooltip.setup." + goal.name().toLowerCase(Locale.ROOT)).append("\n\n");
		if (plan.lighter() > lighter(goal)) {
			text.append(Component.translatable("ephemera.setup.slow", fps, wantedFps)).append("\n");
		}
		if (changes.isEmpty()) {
			text.append(Component.translatable(goal != Goal.REPAIR && SetupRules.tooSlow(fps, wantedFps) ? "ephemera.setup.lightest" : "ephemera.setup.fits"));
		} else {
			int left = LISTED;
			for (Map.Entry<String, Object> change : changes.entrySet()) {
				if (left-- == 0) break;
				text.append(line(bindings.get(change.getKey()), change.getValue())).append("\n");
			}
			if (changes.size() > LISTED) text.append(Component.translatable("ephemera.setup.more", changes.size() - LISTED));
		}
		shownGoal = goal;
		shown = text;
		shownAt = now;
		return text;
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static Component line(Binding binding, Object value) {
		return Component.translatable("ephemera.setup.change", binding.label(), binding.format(binding.get()), binding.format(value));
	}

	private Map<String, Object> values() {
		if (bindings == null) {
			bindings = new LinkedHashMap<>();
			for (SettingRow row : pages.get()) {
				if (row instanceof SettingRow.OptionRow<?> option && option.settable()) bindings.putIfAbsent(key(option.binding), option.binding);
			}
		}
		Map<String, Object> values = new LinkedHashMap<>();
		bindings.forEach((key, binding) -> values.put(key, binding.get()));
		return values;
	}

	/** Minecraft's options by translation key, because their own name depends on the language. */
	private static String key(Binding<?> binding) {
		return binding.isVanilla() && binding.label().getContents() instanceof TranslatableContents caption ? caption.getKey() : binding.id();
	}

	private static String text(String key) {
		return Component.translatable(key).getString();
	}
}
