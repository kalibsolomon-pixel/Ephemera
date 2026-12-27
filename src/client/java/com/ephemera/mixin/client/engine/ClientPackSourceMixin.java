package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.resources.ClientPackSource;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.VanillaPackResources;
import net.minecraft.server.packs.VanillaPackResourcesBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Exposes Ephemera's bundled client assets (translations, settings blur post-effect, custom fonts,
 * and shaders) through the built-in pack when Fabric API's resource loader is not installed.
 *
 * <p>Stands down completely whenever {@code fabric-resource-loader-v0} or
 * {@code fabric-resource-loader-v1} is present so Fabric's mod resource pack handles asset mounting
 * normally without duplication.
 */
@Mixin(ClientPackSource.class)
abstract class ClientPackSourceMixin {
	@Unique
	private static boolean ephemera$loggedStandaloneMount;

	@WrapOperation(
		method = "createVanillaPackSource",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/server/packs/VanillaPackResourcesBuilder;build(Lnet/minecraft/server/packs/PackLocationInfo;)Lnet/minecraft/server/packs/VanillaPackResources;"
		)
	)
	private static VanillaPackResources ephemera$mountBundledAssetsWhenStandalone(
		VanillaPackResourcesBuilder builder,
		PackLocationInfo info,
		Operation<VanillaPackResources> original
	) {
		try {
			FabricLoader loader = FabricLoader.getInstance();
			if (!loader.isModLoaded("fabric-resource-loader-v0") && !loader.isModLoaded("fabric-resource-loader-v1")) {
				loader.getModContainer("ephemera").ifPresent(mod -> {
					boolean exposed = false;
					String assetsDir = PackType.CLIENT_RESOURCES.getDirectory();
					for (Path root : mod.getRootPaths()) {
						Path assets = root.resolve(assetsDir);
						if (Files.isDirectory(assets)) {
							if (!exposed) {
								builder.exposeNamespace("ephemera");
								exposed = true;
							}
							builder.pushAssetPath(PackType.CLIENT_RESOURCES, assets);
						}
					}
					if (exposed && !ephemera$loggedStandaloneMount) {
						ephemera$loggedStandaloneMount = true;
						EphemeraCommon.LOGGER.info("Mounted bundled Ephemera client assets into built-in pack (Fabric Resource Loader not installed)");
					}
				});
			}
		} catch (Throwable t) {
			EphemeraCommon.LOGGER.debug("Standalone Ephemera client asset mount skipped: {}", t.toString());
		}
		return original.call(builder, info);
	}
}
