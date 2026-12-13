package com.ephemera.render.backend;

import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.Instruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FrameGraphResourcesTest {
	/** The empty list substitution is safe only at the read-only iteration site. */
	@Test
	void acquireListIsOnlyIteratedDuringExecution() throws IOException {
		try (var source = FrameGraphBuilder.class.getResourceAsStream("FrameGraphBuilder.class")) {
			assertNotNull(source);
			int reads = 0;
			for (var method : ClassFile.of().parse(source.readAllBytes()).methods()) {
				if (!method.methodName().equalsString("execute")) continue;
				var code = method.code().orElseThrow().elementStream().filter(Instruction.class::isInstance).toList();
				for (int i = 0; i < code.size(); i++) {
					if (code.get(i) instanceof FieldInstruction field && field.name().equalsString("resourcesToAcquire")) {
						var invoke = assertInstanceOf(InvokeInstruction.class, code.get(i + 1));
						assertEquals("iterator", invoke.name().stringValue());
						reads++;
					}
				}
			}
			assertEquals(1, reads);
		}
	}
}
