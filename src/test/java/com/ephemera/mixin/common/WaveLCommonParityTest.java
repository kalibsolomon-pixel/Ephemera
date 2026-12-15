package com.ephemera.mixin.common;

import static org.junit.jupiter.api.Assertions.*;

import com.ephemera.engine.common.EntityClassIndex;
import java.lang.reflect.Field;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

final class WaveLCommonParityTest {
	@Test
	void styleFastHashMixinMatchesVanillaStyleHashCodeBitForBit() throws Exception {
		Style[] samples = new Style[] {
			Style.EMPTY,
			Style.EMPTY.withColor(TextColor.fromRgb(0xFFAA00)).withBold(true),
			Style.EMPTY.withItalic(true).withUnderlined(true).withStrikethrough(false).withObfuscated(true),
			Style.EMPTY.withShadowColor(0x80112233).withInsertion("ephemera")
		};
		String[] fields = {
			"color", "shadowColor", "bold", "italic", "underlined",
			"strikethrough", "obfuscated", "clickEvent", "hoverEvent", "insertion"
		};
		for (Style s : samples) {
			StyleFastHashMixin mixin = new StyleFastHashMixin() {};
			for (String name : fields) {
				Field src = Style.class.getDeclaredField(name);
				src.setAccessible(true);
				Field dst = StyleFastHashMixin.class.getDeclaredField(name);
				dst.setAccessible(true);
				dst.set(mixin, src.get(s));
			}
			int first = mixin.hashCode();
			int second = mixin.hashCode();
			assertEquals(s.hashCode(), first, "Mismatch for style: " + s);
			assertEquals(first, second, "Cached hash must repeat identically");
		}
	}

	private abstract static class PlainEntitySub extends Entity {
		PlainEntitySub(EntityType<?> type, Level level) { super(type, level); }
	}

	private abstract static class CustomBoxEntitySub extends Entity {
		CustomBoxEntitySub(EntityType<?> type, Level level) { super(type, level); }
		@Override
		protected AABB makeBoundingBox(Vec3 pos) { return super.makeBoundingBox(pos); }
	}

	@Test
	void entityClassIndexDetectsMakeBoundingBoxOverride() {
		assertFalse(EntityClassIndex.hasMakeBoundingBoxOverride(Entity.class));
		assertFalse(EntityClassIndex.hasMakeBoundingBoxOverride(PlainEntitySub.class));
		assertTrue(EntityClassIndex.hasMakeBoundingBoxOverride(CustomBoxEntitySub.class));
	}
}
