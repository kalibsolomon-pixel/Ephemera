package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.visuals.VisualsDiagnostics;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/** Pages for the vanilla OpenGL renderer. Every Ephemera toggle is staged until restart. */
enum SettingsTab {
	GENERAL("general", Group.MINECRAFT),
	QUALITY("quality", Group.MINECRAFT),
	RENDERING("rendering", Group.EPHEMERA),
	ENGINE("engine", Group.EPHEMERA),
	DIAGNOSTICS("diagnostics", Group.EPHEMERA);

	enum Group {
		MINECRAFT,
		EPHEMERA;

		String titleKey() {
			return "ephemera.group." + name().toLowerCase(Locale.ROOT);
		}
	}

	final String id;
	final Group group;

	SettingsTab(String id, Group group) {
		this.id = id;
		this.group = group;
	}

	String titleKey() {
		return "ephemera.tab." + id;
	}

	String shortKey() {
		return "ephemera.tab." + id + ".short";
	}

	String subtitleKey() {
		return "ephemera.tab." + id + ".subtitle";
	}

	List<SettingRow> rows(EphemeraConfig c, VanillaVideoOptions vanilla) {
		List<SettingRow> r = new ArrayList<>();
		switch (this) {
			case GENERAL -> vanilla.general(r);
			case QUALITY -> {
				vanilla.quality(r);
				r.add(SettingRow.Header.group("ephemera.section.camera"));
				vanilla.camera(r);
			}
			case RENDERING -> {
				r.add(new SettingRow.Header("ephemera.section.chunks"));
				toggles(r, c, "terrainFastFrustumAndGrid", "terrainFastTranslucentSort",
					"terrainPrefixSumBiomeBlend", "terrainBitmaskMeshing");
				toggles(r, c, "terrainMultiDraw");
				vanilla.add(r, vanilla.options.prioritizeChunkUpdates());
				r.add(new SettingRow.Header("ephemera.section.entities"));
				toggles(r, c, "entityGpuInstancing");
				r.add(new SettingRow.Header("ephemera.section.gui"));
				toggles(r, c, "guiHudRefreshPacing");
			}
			case ENGINE -> {
				r.add(new SettingRow.Header("ephemera.section.engine"));
				toggles(r, c, "engineFastLighting", "engineFastChunkLookup", "engineFastEntityLookup",
					"engineFastWorldgenNoise", "engineFastBiomeLookup", "engineWorkerPriorityIsolation", "networkFastVarInt");
				r.add(new SettingRow.Header("ephemera.section.memory"));
				toggles(r, c, "memoryCompactBlockStates", "memoryDeduplicateShapes");
				r.add(new SettingRow.Header("ephemera.section.loading"));
				toggles(r, c, "loadingParallelStartup", "engineParallelChunkLoading", "engineSkipUnchangedChunkSaves",
					"loadingSkipTitleFade", "loadingSkipLevelLoadDelay");
			}
			case DIAGNOSTICS -> {
				r.add(new SettingRow.Header("ephemera.tab.diagnostics"));
				r.add(SettingRow.frametimeGraph());
				r.add(new SettingRow.Stat("ephemera.stat.backend", VisualsDiagnostics::backendName, () -> colors.text));
				r.add(new SettingRow.Stat("ephemera.stat.mixins",
					() -> text("ephemera.status.mixins", MixinHealth.confirmedApplied().size(),
						MixinHealth.stoodDown().size(), MixinHealth.failed().size()),
					() -> MixinHealth.hasAnyFailure() ? UiTheme.BAD : colors.text));
				r.add(new SettingRow.Action("copyReport", SettingRow.Host::copyDiagnosticsReport)
					.withFeedback("ephemera.action.copyReport.copied", 2000L));
			}
		}
		return r;
	}

	/**
	 * Keep one group per page. Promote groups with direct label matches, and list those rows
	 * first within their group. Ties keep the normal page and row order.
	 */
	static List<SettingRow> search(String query, EphemeraConfig c, VanillaVideoOptions vanilla, Map<SettingsTab, Integer> matches) {
		String[] words = query.toLowerCase(Locale.ROOT).trim().split("\\s+");
		List<SettingRow> results = new ArrayList<>();
		List<SettingRow> indirect = new ArrayList<>();
		for (SettingsTab tab : values()) {
			String page = Component.translatable(tab.titleKey()).getString();
			String section = "";
			List<SettingRow> found = new ArrayList<>();
			int labels = 0;
			for (SettingRow row : tab.rows(c, vanilla)) {
				if (row instanceof SettingRow.Header header) {
					section = header.title.getString();
					continue;
				}
				Component title = row.title();
				if (title == null) continue;
				String label = title.getString();
				if (matchesAll(words, label)) {
					found.add(labels++, row);
				} else {
					Component description = row.description();
					if (matchesAll(words, page, section, label, description == null ? "" : description.getString())) {
						found.add(row);
					}
				}
			}
			if (!found.isEmpty()) {
				List<SettingRow> group = labels > 0 ? results : indirect;
				group.add(new SettingRow.Header(Component.translatable(tab.titleKey())));
				group.addAll(found);
				matches.put(tab, found.size());
			}
		}
		results.addAll(indirect);
		return results;
	}

	private static boolean matchesAll(String[] words, String... fields) {
		String haystack = String.join(" ", fields).toLowerCase(Locale.ROOT);
		for (String word : words) {
			if (!haystack.contains(word)) {
				return false;
			}
		}
		return true;
	}

	enum FilterKind { MODIFIED, RESTART, SHADERS }

	/**
	 * Returns every option row matching {@code filter} across all pages, grouped under one header
	 * per page (invoked by {@code :modified}, {@code :restart}, {@code :shaders}, and clickable toolbar status).
	 */
	static List<SettingRow> searchFiltered(FilterKind filter, EphemeraConfig c, VanillaVideoOptions vanilla,
			Map<SettingsTab, Integer> matches, Predicate<String> restartPending, Predicate<String> shaderPending) {
		List<SettingRow> results = new ArrayList<>();
		for (SettingsTab tab : values()) {
			List<SettingRow> found = new ArrayList<>();
			for (SettingRow row : tab.rows(c, vanilla)) {
				if (row instanceof SettingRow.OptionRow<?> option && option.enabled()) {
					String id = option.binding.id();
					boolean isRestart = option.gate() == SettingRow.OptionRow.Gate.RESTART && restartPending.test(id);
					boolean isShader = option.gate() == SettingRow.OptionRow.Gate.SHADER && shaderPending.test(id);
					boolean match = switch (filter) {
						case MODIFIED -> option.binding.modified() || isRestart || isShader;
						case RESTART -> isRestart;
						case SHADERS -> isShader;
					};
					if (match) {
						found.add(option);
					}
				}
			}
			if (!found.isEmpty()) {
				results.add(new SettingRow.Header(Component.translatable(tab.titleKey())));
				results.addAll(found);
				matches.put(tab, found.size());
			}
		}
		return results;
	}

	/** One screen visit. Bindings read live values even when navigation rebuilds the rows. */
	static final class Changes {
		private record OpeningValue(Binding<?> binding, Object value) {}

		private final List<OpeningValue> opening = new ArrayList<>();
		private Integer badge;

		Changes(List<SettingRow> rows) {
			for (SettingRow row : rows) {
				if (row instanceof SettingRow.OptionRow<?> option) {
					opening.add(new OpeningValue(option.binding, option.binding.get()));
				}
			}
		}

		void refresh() {
			int count = 0;
			for (OpeningValue option : opening) {
				if (!Objects.equals(option.binding().get(), option.value())) {
					count++;
				}
			}
			badge = count == 0 ? null : count;
		}

		Integer badge() {
			return badge;
		}
	}

	private static void toggles(List<SettingRow> rows, EphemeraConfig c, String... fields) {
		for (String f : fields) {
			rows.add(toggle(c, f));
		}
	}

	private static SettingRow.Toggle toggle(EphemeraConfig c, String field) {
		return new SettingRow.Toggle(new Binding.Config<>(c, field, v -> text(v ? "ephemera.ui.on" : "ephemera.ui.off")));
	}

	private static String text(String key, Object... args) {
		return Component.translatable(key, args).getString();
	}

}
