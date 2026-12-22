package com.ephemera.render.terrain;

import java.nio.IntBuffer;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryStack;

/**
 * Checks what the shader's vertex number is in a multi-draw call. OpenGL says it counts from the draw's
 * base vertex, but some old drivers leave that out. The arenas find a vertex's section by its number, so
 * there every section would land in the same place.
 */
final class VertexNumbering {
	private static final String SHADER = """
		#version 330 core
		flat out int number;
		void main() {
			number = gl_VertexID;
			gl_Position = vec4(0.0, 0.0, 0.0, 1.0);
		}
		""";
	private static final int[] EXPECTED = {0, 1, 1024, 1025, 5120, 5121};

	private static @Nullable Boolean known;

	private VertexNumbering() {}

	/** Render thread, outside of render passes. The driver stays the same, so it is asked once. */
	static boolean includesBaseVertex() {
		Boolean result = known;
		if (result == null) known = result = probe();
		return result;
	}

	/** Leaves the OpenGL state as it was. */
	private static boolean probe() {
		int oldProgram = GL33C.glGetInteger(GL33C.GL_CURRENT_PROGRAM);
		// A reload deletes programs, and the current one is then gone once another takes its place.
		if (oldProgram != 0 && GL33C.glGetProgrami(oldProgram, GL33C.GL_DELETE_STATUS) == GL33C.GL_TRUE) oldProgram = 0;
		int oldArray = GL33C.glGetInteger(GL33C.GL_VERTEX_ARRAY_BINDING);
		int oldFeedback = GL33C.glGetInteger(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER_BINDING);
		int oldFirst = GL33C.glGetIntegeri(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER_BINDING, 0);
		long oldStart = GL33C.glGetInteger64i(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER_START, 0);
		long oldSize = GL33C.glGetInteger64i(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER_SIZE, 0);
		boolean oldDiscard = GL33C.glIsEnabled(GL33C.GL_RASTERIZER_DISCARD);
		int shader = GL33C.glCreateShader(GL33C.GL_VERTEX_SHADER);
		int program = GL33C.glCreateProgram();
		int array = GL33C.glGenVertexArrays();
		int indices = GL33C.glGenBuffers();
		int output = GL33C.glGenBuffers();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			GL33C.glShaderSource(shader, SHADER);
			GL33C.glCompileShader(shader);
			GL33C.glAttachShader(program, shader);
			GL33C.glTransformFeedbackVaryings(program, "number", GL33C.GL_INTERLEAVED_ATTRIBS);
			GL33C.glLinkProgram(program);
			if (GL33C.glGetProgrami(program, GL33C.GL_LINK_STATUS) == GL33C.GL_FALSE) return false;
			GL33C.glBindVertexArray(array);
			GL33C.glBindBuffer(GL33C.GL_ELEMENT_ARRAY_BUFFER, indices);
			GL33C.glBufferData(GL33C.GL_ELEMENT_ARRAY_BUFFER, stack.ints(0, 1), GL33C.GL_STATIC_DRAW);
			GL33C.glBindBuffer(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER, output);
			GL33C.glBufferData(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER, EXPECTED.length * 4L, GL33C.GL_STREAM_READ);
			GL33C.glBindBufferBase(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER, 0, output);
			GL33C.glEnable(GL33C.GL_RASTERIZER_DISCARD);
			GL33C.glUseProgram(program);
			PointerBuffer offsets = stack.callocPointer(3);
			GL33C.glBeginTransformFeedback(GL33C.GL_POINTS);
			GL33C.glMultiDrawElementsBaseVertex(GL33C.GL_POINTS, stack.ints(2, 2, 2), GL33C.GL_UNSIGNED_INT, offsets, stack.ints(0, 1024, 5120));
			GL33C.glEndTransformFeedback();
			IntBuffer numbers = stack.callocInt(EXPECTED.length);
			GL33C.glGetBufferSubData(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER, 0L, numbers);
			for (int i = 0; i < EXPECTED.length; i++) {
				if (numbers.get(i) != EXPECTED[i]) return false;
			}
			return true;
		} finally {
			// A size of zero means the whole buffer.
			if (oldSize == 0L) GL33C.glBindBufferBase(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER, 0, oldFirst);
			else GL33C.glBindBufferRange(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER, 0, oldFirst, oldStart, oldSize);
			GL33C.glBindBuffer(GL33C.GL_TRANSFORM_FEEDBACK_BUFFER, oldFeedback);
			if (!oldDiscard) GL33C.glDisable(GL33C.GL_RASTERIZER_DISCARD);
			GL33C.glUseProgram(oldProgram);
			GL33C.glBindVertexArray(oldArray);
			GL33C.glDeleteBuffers(indices);
			GL33C.glDeleteBuffers(output);
			GL33C.glDeleteVertexArrays(array);
			GL33C.glDeleteProgram(program);
			GL33C.glDeleteShader(shader);
		}
	}
}
