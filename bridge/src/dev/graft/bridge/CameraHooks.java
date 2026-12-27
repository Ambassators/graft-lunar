package dev.graft.bridge;

import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import static org.objectweb.asm.Opcodes.*;

/** Supply legacy Freecam's tick, travel, send and receive events on Forge 1.8.9. */
final class CameraHooks {
    private static final String CAMERA = "dev/graft/legacy/Freecam";
    private static final String LIVING = "net/minecraft/entity/EntityLivingBase";
    private static final String PLAYER = "net/minecraft/client/entity/EntityPlayerSP";
    private static final String HANDLER = "net/minecraft/client/network/NetHandlerPlayClient";
    private static final String PACKET = "Lnet/minecraft/network/Packet;";
    private static final String SERVER = "Lnet/minecraft/network/play/server/";

    private CameraHooks() {}

    static boolean target(String name) {
        return RenderFixes.MINECRAFT.equals(name) || LIVING.equals(name)
                || PLAYER.equals(name) || HANDLER.equals(name);
    }

    static void patch(ClassNode node) {
        if (RenderFixes.MINECRAFT.equals(node.name)) {
            method(node, "func_71407_l", "()V").instructions.insert(call("preTick", "()V"));
            return;
        }
        if (LIVING.equals(node.name)) {
            InsnList code = new InsnList();
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(call("preLivingTravel", "(L" + LIVING + ";)V"));
            method(node, "func_70636_d", "()V").instructions.insert(code);
        } else if (PLAYER.equals(node.name)) {
            // Some Forge builds leave the movement history fields private.
            int found = 0;
            for (FieldNode field : node.fields) {
                switch (field.name) {
                    case "field_175172_bI": case "field_175166_bJ": case "field_175167_bK":
                    case "field_175164_bL": case "field_175165_bM": case "field_175168_bP":
                        field.access = (field.access & ~(ACC_PRIVATE | ACC_PROTECTED)) | ACC_PUBLIC;
                        found++;
                }
            }
            if (found != 6) throw new IllegalStateException("Incomplete player movement history");
        } else if (HANDLER.equals(node.name)) {
            packet(method(node, "func_147297_a", "(" + PACKET + ")V"), true);
            packet(method(node, "func_147258_a", "(" + SERVER + "S08PacketPlayerPosLook;)V"), false);
            packet(method(node, "func_147244_a", "(" + SERVER + "S12PacketEntityVelocity;)V"), false);
            packet(method(node, "func_147283_a", "(" + SERVER + "S27PacketExplosion;)V"), false);
        }
        // Freecam checks the loaded classes before it allows the player to fly.
        node.visitField(ACC_PUBLIC | ACC_STATIC | ACC_FINAL | ACC_SYNTHETIC,
                "graft$freecamHooks", "Z", null, Integer.valueOf(1)).visitEnd();
    }

    private static MethodNode method(ClassNode node, String name, String desc) {
        for (MethodNode method : node.methods) {
            if (name.equals(method.name) && desc.equals(method.desc)) return method;
        }
        throw new IllegalStateException("Missing " + node.name + "." + name + desc);
    }

    private static void packet(MethodNode method, boolean outgoing) {
        InsnList code = new InsnList();
        LabelNode original = new LabelNode();
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new VarInsnNode(ALOAD, 1));
        String args = "(L" + HANDLER + ";" + PACKET + ")";
        if (outgoing) {
            code.add(call("send", args + PACKET));
            code.add(new VarInsnNode(ASTORE, 1));
            code.add(new VarInsnNode(ALOAD, 1));
            code.add(new JumpInsnNode(IFNONNULL, original));
        } else {
            code.add(call("receive", args + "Z"));
            code.add(new JumpInsnNode(IFEQ, original));
        }
        code.add(new InsnNode(RETURN));
        code.add(original);
        code.add(new FrameNode(F_SAME, 0, null, 0, null));
        code.add(new InsnNode(NOP));
        method.instructions.insert(code);
    }

    private static MethodInsnNode call(String name, String desc) {
        return new MethodInsnNode(INVOKESTATIC, CAMERA, name, desc, false);
    }
}
