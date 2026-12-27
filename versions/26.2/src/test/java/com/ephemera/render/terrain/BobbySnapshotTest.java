package com.ephemera.render.terrain;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.storage.TagValueOutput;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BobbySnapshotTest {
	@Test
	void emptyComponentAndTypeTagsExactlyMatchVanillaAndNeverAlias() throws Exception {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		var vanilla = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
		var fast = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
		vanilla.store("components", DataComponentMap.CODEC, DataComponentMap.EMPTY);
		BlockEntity.addEntityType(vanilla, BlockEntityTypes.BRUSHABLE_BLOCK);
		assertFalse(BobbySnapshot.emptyComponents(fast, "components", DataComponentMap.EMPTY));
		BobbySnapshot.enter();
		try {
			assertFalse(BobbySnapshot.emptyComponents(fast, "components",
				DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 4).build()));
			assertFalse(BobbySnapshot.emptyComponents(fast, "other", DataComponentMap.EMPTY));
			assertTrue(BobbySnapshot.emptyComponents(fast, "components", DataComponentMap.EMPTY));
			assertTrue(BobbySnapshot.type(fast, "id", BlockEntityTypes.BRUSHABLE_BLOCK));
			assertArrayEquals(bytes(vanilla.buildResult()), bytes(fast.buildResult()));
			var other = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
			assertTrue(BobbySnapshot.emptyComponents(other, "components", DataComponentMap.EMPTY));
			assertNotSame(fast.buildResult().get("components"), other.buildResult().get("components"));
		} finally {
			BobbySnapshot.exit();
		}
		assertFalse(BobbySnapshot.type(fast, "id", BlockEntityTypes.BRUSHABLE_BLOCK));
	}

	private byte[] bytes(CompoundTag tag) throws Exception {
		var out = new ByteArrayOutputStream();
		NbtIo.write(tag, new DataOutputStream(out));
		return out.toByteArray();
	}
}
