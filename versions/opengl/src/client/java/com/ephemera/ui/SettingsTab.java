package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.visuals.PerformanceRecorder;
import com.ephemera.visuals.VisualsDiagnostics;
import net.minecraft.client.Minecraft;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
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

		private final String titleKey;
		private final Component titleComponent;

		Group() {
			this.titleKey = "ephemera.group." + name().toLowerCase(Locale.ROOT);
			this.titleComponent = Component.translatable(this.titleKey);
		}

		String titleKey() {
			return titleKey;
		}

		Component titleComponent() {
			return titleComponent;
		}
	}

	private static final SettingsTab[] ALL_TABS = values();
	private static Language cachedOnOffLang;
	private static String cachedOnText;
	private static String cachedOffText;
	private static final Function<Boolean, String> ON_OFF_FORMAT = v -> {
		Language lang = Language.getInstance();
		if (cachedOnOffLang != lang) {
			cachedOnOffLang = lang;
			cachedOnText = Component.translatable("ephemera.ui.on").getString();
			cachedOffText = Component.translatable("ephemera.ui.off").getString();
		}
		return Boolean.TRUE.equals(v) ? cachedOnText : cachedOffText;
	};

	final String id;
	final Group group;
	private final String titleKey;
	private final String shortKey;
	private final String subtitleKey;
	private final Component titleComponent;
	private final Component shortComponent;
	private final Component subtitleComponent;

	SettingsTab(String id, Group group) {
		this.id = id;
		this.group = group;
		this.titleKey = "ephemera.tab." + id;
		this.shortKey = "ephemera.tab." + id + ".short";
		this.subtitleKey = "ephemera.tab." + id + ".subtitle";
		this.titleComponent = Component.translatable(this.titleKey);
		this.shortComponent = Component.translatable(this.shortKey);
		this.subtitleComponent = Component.translatable(this.subtitleKey);
	}

	String titleKey() {
		return titleKey;
	}

	String shortKey() {
		return shortKey;
	}

	String subtitleKey() {
		return subtitleKey;
	}

	Component titleComponent() {
		return titleComponent;
	}

	Component shortComponent() {
		return shortComponent;
	}

	Component subtitleComponent() {
		return subtitleComponent;
	}

	List<SettingRow> rows(EphemeraConfig c, VanillaVideoOptions vanilla) {
		List<SettingRow> r = new ArrayList<>(20);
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
				toggles(r, c, "terrainMultiDraw", "terrainAnimateOnlyVisibleTextures");
				vanilla.add(r, vanilla.options.prioritizeChunkUpdates());
				r.add(new SettingRow.Header("ephemera.section.entities"));
				toggles(r, c, "entityGpuInstancing");
				r.add(new SettingRow.Header("ephemera.section.gui"));
				toggles(r, c, "guiHudRefreshPacing");
				if (MixinHealth.isApplied("GuiItemPaceMixin")) {
					toggles(r, c, "guiGlintRateLimit");
					Binding.Config<Number> glint = new Binding.Config<>(c, "guiGlintFps", v -> text("ephemera.unit.fps", v.intValue()));
					r.add(new SettingRow.Slider<>(glint, SettingRow.SliderModel.range(10, 240, 5, glint.isIntField()), false)
						.dependsOn("guiGlintRateLimit", () -> c.guiGlintRateLimit));
				}
			}
			case ENGINE -> {
				r.add(new SettingRow.Header("ephemera.section.engine"));
				toggles(r, c, "engineFastLighting", "engineFastChunkLookup", "engineFastEntityLookup",
					"engineFastWorldgenNoise", "engineFastBiomeLookup", "engineWorkerPriorityIsolation", "networkFastVarInt");
				r.add(new SettingRow.Header("ephemera.section.memory"));
				toggles(r, c, "memoryCompactBlockStates", "memoryDeduplicateShapes");
				if (JavaSettingsHint.canCopy()) {
					r.add(new SettingRow.Action("copyJavaSettings", host -> JavaSettingsHint.copy())
						.withFeedback("ephemera.action.copyJavaSettings.copied", 2000L));
				}
				r.add(new SettingRow.Header("ephemera.section.loading"));
				toggles(r, c, "loadingParallelStartup", "engineParallelChunkLoading", "engineSkipUnchangedChunkSaves",
					"loadingSkipTitleFade", "loadingSkipLevelLoadDelay");
			}
			case DIAGNOSTICS -> {
				SetupTool.add(r, c, () -> {
					List<SettingRow> pages = new ArrayList<>();
					for (SettingsTab tab : ALL_TABS) {
						if (tab != DIAGNOSTICS) pages.addAll(tab.rows(c, vanilla));
					}
					return pages;
				});
				r.add(new SettingRow.Header("ephemera.section.recording"));
				r.add(new SettingRow.Stat("ephemera.stat.recorder", () -> text(PerformanceRecorder.recording()
					? "ephemera.recording.on" : "ephemera.recording.off"), () -> PerformanceRecorder.recording() ? UiTheme.GOOD : colors.text));
				r.add(new SettingRow.Action("record", (row, host) -> {
					if (Minecraft.getInstance().level == null && !PerformanceRecorder.recording()) row.flash(Component.translatable("ephemera.recording.world"), 3000L);
					else PerformanceRecorder.toggle();
				}));
				r.add(new SettingRow.Action("openRecordings", host -> {
					PerformanceRecorder.folder().toFile().mkdirs();
					Util.getPlatform().openPath(PerformanceRecorder.folder());
				}));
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
		return search(query, tab -> tab.rows(c, vanilla), matches);
	}

	static List<SettingRow> search(String query, Function<SettingsTab, List<SettingRow>> rowSource, Map<SettingsTab, Integer> matches) {
		String trimmed = query.trim();
		if (trimmed.isEmpty()) return List.of();
		String[] words = trimmed.split("\\s+");
		List<SettingRow> results = new ArrayList<>();
		List<SettingRow> indirect = new ArrayList<>();
		List<SettingRow> found = new ArrayList<>();
		for (SettingsTab tab : ALL_TABS) {
			String page = tab.titleComponent().getString();
			String section = "";
			found.clear();
			int labels = 0;
			for (SettingRow row : rowSource.apply(tab)) {
				if (row instanceof SettingRow.Header header) {
					section = header.headerText();
					continue;
				}
				String label = row.titleText();
				if (label == null) continue;
				if (matchesAllWords(words, label, null, null, null)) {
					found.add(labels++, row);
				} else {
					Component description = row.searchText();
					String descText = description == null ? null : description.getString();
					if (matchesAllWords(words, page, section, label, descText)) {
						found.add(row);
					}
				}
			}
			if (!found.isEmpty()) {
				List<SettingRow> group = labels > 0 ? results : indirect;
				group.add(new SettingRow.Header(tab.titleComponent()));
				group.addAll(found);
				matches.put(tab, found.size());
			}
		}
		results.addAll(indirect);
		return results;
	}

	private static boolean matchesAllWords(String[] words, String f0, String f1, String f2, String f3) {
		for (String word : words) {
			boolean hit = (f0 != null && UiTheme.indexOfIgnoreCase(f0, word, 0) >= 0)
				|| (f1 != null && UiTheme.indexOfIgnoreCase(f1, word, 0) >= 0)
				|| (f2 != null && UiTheme.indexOfIgnoreCase(f2, word, 0) >= 0)
				|| (f3 != null && UiTheme.indexOfIgnoreCase(f3, word, 0) >= 0);
			if (!hit) {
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
		return searchFiltered(filter, tab -> tab.rows(c, vanilla), matches, restartPending, shaderPending);
	}

	static List<SettingRow> searchFiltered(FilterKind filter, Function<SettingsTab, List<SettingRow>> rowSource,
			Map<SettingsTab, Integer> matches, Predicate<String> restartPending, Predicate<String> shaderPending) {
		List<SettingRow> results = new ArrayList<>();
		List<SettingRow> found = new ArrayList<>();
		for (SettingsTab tab : ALL_TABS) {
			found.clear();
			for (SettingRow row : rowSource.apply(tab)) {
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
				results.add(new SettingRow.Header(tab.titleComponent()));
				results.addAll(found);
				matches.put(tab, found.size());
			}
		}
		return results;
	}

	/** One screen visit. Bindings read live values even when navigation rebuilds the rows. */
	static final class Changes {
		private final Binding<?>[] bindings;
		private final Object[] openingValues;
		private Integer badge;

		Changes(List<SettingRow> rows, EphemeraSettingsScreen.UndoState opening) {
			int n = 0;
			for (int i = 0, len = rows.size(); i < len; i++) {
				if (rows.get(i) instanceof SettingRow.OptionRow<?>) n++;
			}
			this.bindings = new Binding<?>[n];
			this.openingValues = new Object[n];
			int idx = 0;
			for (int i = 0, len = rows.size(); i < len; i++) {
				if (rows.get(i) instanceof SettingRow.OptionRow<?> option) {
					bindings[idx] = option.binding;
					openingValues[idx] = option.binding.valueIn(opening);
					idx++;
				}
			}
		}

		void refresh() {
			int count = 0;
			for (int i = 0; i < bindings.length; i++) {
				if (!bindings[i].equalsValue(openingValues[i])) {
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
		return new SettingRow.Toggle(new Binding.Config<>(c, field, ON_OFF_FORMAT));
	}

	private static String text(String key, Object... args) {
		return Component.translatable(key, args).getString();
	}

}
