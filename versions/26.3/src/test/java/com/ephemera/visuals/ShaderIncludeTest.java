package com.ephemera.visuals;

import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.shaderc.ShadercIncludeResult;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ShaderIncludeTest {
	@Test
	void reloadingReadsOnlyTheDeclaredUtf8Bytes() {
		try (var stack = MemoryStack.stackPush()) {
			String source = "// fog \u2601\n#endif\n";
			var bytes = stack.UTF8(source + "stale }");
			bytes.limit(source.getBytes(StandardCharsets.UTF_8).length);
			var include = ShadercIncludeResult.calloc(stack).content(bytes);
			assertEquals(source, ShaderPatchService.readInclude(include.address()));
		}
	}
}
