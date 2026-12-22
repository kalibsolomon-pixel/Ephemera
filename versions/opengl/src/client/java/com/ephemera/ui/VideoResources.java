package com.ephemera.ui;

import com.ephemera.EphemeraClient;
import com.ephemera.EphemeraCommon;
import com.mojang.blaze3d.font.GlyphProvider;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.font.providers.TrueTypeGlyphProviderDefinition;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Fabric Loader alone doesn't register mod assets. Keep the fallback local to this screen. */
final class VideoResources {
	private static final Map<String, String> ENGLISH = loadEnglish();

	private static Map<String, String> loadEnglish() {
		var labels = new HashMap<String, String>();
		try (var stream = VideoResources.class.getResourceAsStream("/assets/ephemera/lang/en_us.json")) {
			if (stream != null) Language.loadFromJson(stream, labels::put);
		} catch (IOException e) {
			EphemeraClient.LOGGER.warn("Could not load settings labels", e);
		}
		return labels;
	}

	static MutableComponent tr(String key, Object... args) {
		return Component.translatableWithFallback(key, ENGLISH.get(key), args);
	}

	static boolean has(String key) {
		return Language.getInstance().has(key) || ENGLISH.containsKey(key);
	}

	static GlyphProvider load(TrueTypeGlyphProviderDefinition definition) throws IOException {
		var loader = definition.unpack().left().orElseThrow();
		var resources = Minecraft.getInstance().getResourceManager();
		if (resources.getResource(definition.location().withPrefix("font/")).isPresent()) return loader.load(resources);
		var mod = FabricLoader.getInstance().getModContainer(EphemeraCommon.MOD_ID).orElseThrow();
		var root = mod.findPath("assets/ephemera/font").orElseThrow().getParent().getParent().getParent();
		var info = new PackLocationInfo(EphemeraCommon.MOD_ID, Component.literal("Ephemera"), PackSource.BUILT_IN, Optional.empty());
		try (var bundled = new MultiPackResourceManager(PackType.CLIENT_RESOURCES, List.of(new PathPackResources(info, root)))) {
			return loader.load(bundled);
		}
	}
}
