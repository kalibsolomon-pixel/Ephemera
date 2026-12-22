package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.GlVendor;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.blaze3d.opengl.BufferStorage;
import org.lwjgl.opengl.GL11C;
import org.objectweb.asm.Opcodes;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Backport of the 26.3 fix for MC-308593: water, lava and other animated textures are invisible or
 * black on Intel HD 2500/4000 because their drivers lose texture uploads from persistently mapped
 * buffers. {@code -Dephemera.gl.persistentMapping=true|false} overrides the detection.
 */
@Mixin(BufferStorage.class)
abstract class GlIntelGen7BufferStorageMixin {
	@ModifyExpressionValue(method = "create", at = @At(value = "FIELD", opcode = Opcodes.GETSTATIC,
		target = "Lcom/mojang/blaze3d/opengl/GlDevice;USE_GL_ARB_buffer_storage:Z"))
	private static boolean ephemera$avoidBrokenPersistentMapping(boolean allowed) {
		if (!allowed) {
			return false;
		}
		String override = System.getProperty("ephemera.gl.persistentMapping", "auto");
		String renderer = GL11C.glGetString(GL11C.GL_RENDERER);
		boolean broken = "false".equals(override)
			|| !"true".equals(override) && GlVendor.couldBeIntelGen7(renderer, GL11C.glGetString(GL11C.GL_VENDOR));
		if (broken) {
			LoggerFactory.getLogger("Ephemera").info(
				"Not using persistent buffer mapping on {}: it breaks animated textures such as water (MC-308593)", renderer);
		}
		return !broken;
	}
}
