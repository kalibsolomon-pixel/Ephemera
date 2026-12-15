package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;

/**
 * Explicit byte offsets for the supported 26.3 default formats.
 *
 * <p>26.3 added {@code UV3} at semantic index 5 in {@code BufferBuilder.elementNames}
 * ({@code [Position, Color, UV0, UV1, UV2, UV3, Normal, LineWidth]}), shifting {@code Normal}
 * to bit 6 and {@code LineWidth} to bit 7 ({@code elements.length == 8}).
 */
public enum FastVertexLayout {
	BLOCK(DefaultVertexFormat.BLOCK, 28, 12, 16, -1, 24, -1, -1, true),
	ENTITY(DefaultVertexFormat.ENTITY, 36, 12, 16, 24, 28, 32, -1, true),
	POSITION_TEX_COLOR_NORMAL(DefaultVertexFormat.POSITION_TEX_COLOR_NORMAL, 28, 20, 12, -1, -1, 24, -1, true),
	POSITION_TEX(DefaultVertexFormat.POSITION_TEX, 20, -1, 12, -1, -1, -1, -1, true),
	PARTICLE(DefaultVertexFormat.PARTICLE, 28, 20, 12, -1, 24, -1, -1, false),
	UI_TEXT(DefaultVertexFormat.POSITION_TEX_COLOR, 24, 20, 12, -1, -1, -1, -1, false),
	UI_COLOR(DefaultVertexFormat.POSITION_COLOR, 16, 12, -1, -1, -1, -1, -1, false),
	WORLD_TEXT(DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR, 28, 24, 12, -1, 20, -1, -1, false),
	COLOR_FIRST_TEXT(DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP, 28, 12, 16, -1, 24, -1, -1, false),
	LINES(DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH, 24, 12, -1, -1, -1, 16, 20, false);

	private static final FastVertexLayout[] LAYOUTS = values();

	final int stride;
	final int color;
	final int uv;
	final int overlay;
	final int light;
	final int normal;
	final int lineWidth;
	final boolean model;
	private final VertexFormat format;
	private final boolean validated;
	private final int mask;
	private final VertexFormatElement elPos;
	private final VertexFormatElement elColor;
	private final VertexFormatElement elUv0;
	private final VertexFormatElement elUv1;
	private final VertexFormatElement elUv2;
	private final VertexFormatElement elNormal;
	private final VertexFormatElement elLineWidth;

	FastVertexLayout(VertexFormat format, int stride, int color, int uv, int overlay, int light, int normal, int lineWidth, boolean model) {
		this.format = format;
		this.stride = stride;
		this.color = color;
		this.uv = uv;
		this.overlay = overlay;
		this.light = light;
		this.normal = normal;
		this.lineWidth = lineWidth;
		this.model = model;
		this.mask = (color >= 0 ? 1 << 1 : 0) | (uv >= 0 ? 1 << 2 : 0) | (overlay >= 0 ? 1 << 3 : 0)
			| (light >= 0 ? 1 << 4 : 0) | (normal >= 0 ? 1 << 6 : 0) | (lineWidth >= 0 ? 1 << 7 : 0);
		this.elPos = format.getElement("Position");
		this.elColor = format.getElement("Color");
		this.elUv0 = format.getElement("UV0");
		this.elUv1 = format.getElement("UV1");
		this.elUv2 = format.getElement("UV2");
		this.elNormal = format.getElement("Normal");
		this.elLineWidth = format.getElement("LineWidth");
		this.validated = format.getStepRate() == 0 && format.getVertexSize() == stride
			&& format.getElements().size() == Integer.bitCount(mask) + 1
			&& matches(elPos, GpuFormat.RGB32_FLOAT, 0)
			&& matches(elColor, GpuFormat.RGBA8_UNORM, color)
			&& matches(elUv0, GpuFormat.RG32_FLOAT, uv)
			&& matches(elUv1, GpuFormat.RG16_SINT, overlay)
			&& matches(elUv2, GpuFormat.RG16_SINT, light)
			&& format.getElement("UV3") == null
			&& matches(elNormal, GpuFormat.RGBA8_SNORM, normal)
			&& matches(elLineWidth, GpuFormat.R32_FLOAT, lineWidth);
	}

	public static FastVertexLayout validate(VertexFormat format, FastBufferState builder) {
		for (FastVertexLayout layout : LAYOUTS) {
			if (layout != LINES && format == layout.format) {
				return layout.validated && layout.matchesBuilder(builder) ? layout : null;
			}
		}
		return null;
	}

	public static FastVertexLayout validateLines(VertexFormat format, FastBufferState builder) {
		return format == LINES.format && LINES.validated && LINES.matchesBuilder(builder) ? LINES : null;
	}

	private boolean matchesBuilder(FastBufferState builder) {
		VertexFormatElement[] elements = builder.ephemera$elements();
		return builder.ephemera$vertexSize() == stride && builder.ephemera$initialElementsToFill() == mask
			&& elements.length == 8 && elements[0] == elPos
			&& elements[1] == elColor && elements[2] == elUv0
			&& elements[3] == elUv1 && elements[4] == elUv2
			&& elements[5] == null
			&& elements[6] == elNormal && elements[7] == elLineWidth;
	}

	private static boolean matches(VertexFormatElement element, GpuFormat type, int offset) {
		return offset < 0 ? element == null : element != null && element.format() == type && element.offset() == offset;
	}

	/**
	 * Unaligned 64-bit native memory store for LWJGL 3.4.3 (MC 26.3), whose FFM backend enforces
	 * 8-byte alignment on {@code memPutLong} when debug checks are enabled (strides 36 and 20 are
	 * 4 mod 8).
	 */
	static void putLongUnaligned(long address, long value) {
		org.lwjgl.system.MemoryUtil.memPutLongUnaligned(address, value);
	}
}
