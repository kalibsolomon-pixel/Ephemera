package com.ephemera.mixin;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * The local DisplayEntry record cannot be named from Java. Fuse only this exact straight-line
 * stream expression, preserving vanilla's predicate, comparator, mapper and array constructor.
 * Independent redirects would leave a partially replaced pipeline if another mod edits a stage.
 */
final class SidebarPipeline {
	private static final String HUD = "net/minecraft/client/gui/Hud";
	private static final String BOARD = "Lnet/minecraft/world/scores/Scoreboard;";
	private static final String FORMAT = "Lnet/minecraft/network/chat/numbers/NumberFormat;";
	private static final String ENTRY = "L" + HUD + "$1DisplayEntry;";
	private static final String STREAM = "Ljava/util/stream/Stream;";
	private static final String HELPER = "ephemera$sidebarEntries";
	private static final String DESC = "(Ljava/util/Collection;Ljava/util/function/Predicate;Ljava/util/Comparator;L"
		+ HUD + ";" + BOARD + FORMAT + "Ljava/lang/invoke/MethodHandle;Ljava/util/function/IntFunction;)[Ljava/lang/Object;";

	private SidebarPipeline() {}

	static boolean link(ClassNode target) {
		if (!HUD.equals(target.name)) return false;
		MethodNode sidebar = null;
		boolean helper = false;
		for (MethodNode m : target.methods) {
			if (m.name.equals(HELPER) && m.desc.equals(DESC) && (m.access & Opcodes.ACC_STATIC) != 0) helper = true;
			if (m.name.equals("displayScoreboardSidebar") && m.desc.equals(
					"(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/world/scores/Objective;)V")) sidebar = m;
		}
		if (!helper || sidebar == null) return false;
		AbstractInsnNode[] code = new AbstractInsnNode[15];
		int count = 0;
		for (var insn : sidebar.instructions) {
			if (insn.getOpcode() < 0) {
				if (count > 0 && insn.getType() == AbstractInsnNode.FRAME) return false;
				continue;
			}
			if (count == 0 && !(insn instanceof MethodInsnNode call && call.owner.equals("java/util/Collection")
					&& call.name.equals("stream") && call.desc.equals("()" + STREAM))) continue;
			code[count++] = insn;
			if (count == code.length) break;
		}
		if (count != code.length || !lambda(code[1], "0", "()Ljava/util/function/Predicate;")
				|| !stage(code[2], "filter", "(Ljava/util/function/Predicate;)" + STREAM)
				|| !(code[3] instanceof FieldInsnNode order && order.getOpcode() == Opcodes.GETSTATIC
					&& order.owner.equals(HUD) && order.name.equals("SCORE_DISPLAY_ORDER") && order.desc.equals("Ljava/util/Comparator;"))
				|| !stage(code[4], "sorted", "(Ljava/util/Comparator;)" + STREAM)
				|| !(code[5] instanceof LdcInsnNode limit && Long.valueOf(15).equals(limit.cst))
				|| !stage(code[6], "limit", "(J)" + STREAM)
				|| !load(code[7], 0) || !load(code[8], 3) || !load(code[9], 4)
				|| !lambda(code[10], "1", "(L" + HUD + ";" + BOARD + FORMAT + ")Ljava/util/function/Function;")
				|| !stage(code[11], "map", "(Ljava/util/function/Function;)" + STREAM)
				|| !lambda(code[12], "2", "()Ljava/util/function/IntFunction;")
				|| !stage(code[13], "toArray", "(Ljava/util/function/IntFunction;)[Ljava/lang/Object;")
				|| !(code[14] instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST && cast.desc.equals("[" + ENTRY))) {
			return false;
		}
		Handle mapper = (Handle) ((InvokeDynamicInsnNode) code[10]).bsmArgs[1];
		if (mapper.getTag() != Opcodes.H_INVOKEVIRTUAL || !mapper.getDesc().equals(
				"(" + BOARD + FORMAT + "Lnet/minecraft/world/scores/PlayerScoreEntry;)" + ENTRY)) return false;

		for (int index : new int[] {0, 2, 4, 5, 6, 11}) sidebar.instructions.remove(code[index]);
		sidebar.instructions.set(code[10], new LdcInsnNode(mapper));
		sidebar.instructions.set(code[13], new MethodInsnNode(Opcodes.INVOKESTATIC, HUD, HELPER, DESC, false));
		sidebar.maxStack = Math.max(sidebar.maxStack, 8);
		return true;
	}

	private static boolean lambda(AbstractInsnNode node, String suffix, String desc) {
		return node instanceof InvokeDynamicInsnNode call && call.desc.equals(desc)
			&& call.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory") && call.bsm.getName().equals("metafactory")
			&& call.bsmArgs.length == 3 && call.bsmArgs[1] instanceof Handle h && h.getOwner().equals(HUD)
			&& h.getName().equals("lambda$displayScoreboardSidebar$" + suffix);
	}

	private static boolean stage(AbstractInsnNode node, String name, String desc) {
		return node instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEINTERFACE
			&& call.owner.equals("java/util/stream/Stream") && call.name.equals(name) && call.desc.equals(desc);
	}

	private static boolean load(AbstractInsnNode node, int slot) {
		return node instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == slot;
	}
}
