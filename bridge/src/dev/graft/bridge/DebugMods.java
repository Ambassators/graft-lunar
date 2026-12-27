package dev.graft.bridge;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Graft freecam and local Inventory settings. */
final class DebugMods implements ClassFileTransformer {
    private static final String APOLLO = "[Apollo] [Mod Settings] %s.%s updated to '%s'";

    private DebugMods() {
    }

    static void install(Instrumentation instrumentation) {
        instrumentation.addTransformer(new DebugMods(), false);
    }

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
        if (name == null || redefined != null || !GraftBridge.graftPresent()) {
            return null;
        }
        boolean camera = CameraHooks.target(name);
        if (!camera && !name.startsWith("com/moonsworth/lunar/client/")) return null;
        boolean spec = !camera && contains(bytes, "specLookKey");
        if (!camera && !spec && !contains(bytes, APOLLO)) return null;
        String mod = camera ? "Freecam in " + name : spec ? "J key conflict guard" : "Inventory";
        try {
            ClassReader reader = new ClassReader(bytes);
            ClassNode node = new ClassNode();
            reader.accept(node, 0);
            if (camera) {
                CameraHooks.patch(node);
            }
            else if (spec) {
                reserveCameraKey(node);
            }
            else {
                keepLocalSettings(targetMethod(node));
            }
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            byte[] result = writer.toByteArray();
            AgentLog.log("debug mods: " + mod + " installed");
            return result;
        }
        catch (Throwable error) {
            AgentLog.log("debug mods: left " + mod + " unchanged", error);
            return null;
        }
    }

    // Singleplayer may have both cameras bound to J. Keep Lunar's other bindings intact.
    // Graft's camera works independently even when this class is absent.
    private static void reserveCameraKey(ClassNode node) {
        for (MethodNode method : node.methods) {
            if (!"start".equals(method.name) || !"()V".equals(method.desc)) continue;
            InsnList code = new InsnList();
            LabelNode original = new LabelNode();
            code.add(new IntInsnNode(Opcodes.BIPUSH, 36)); // LWJGL KEY_J
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "org/lwjgl/input/Keyboard", "isKeyDown", "(I)Z", false));
            code.add(new JumpInsnNode(Opcodes.IFEQ, original));
            code.add(new InsnNode(Opcodes.RETURN));
            insertBeforeOriginal(method, code, original);
            return;
        }
        throw new IllegalStateException("no Lunar camera shortcut");
    }

    private static MethodNode targetMethod(ClassNode node) {
        MethodNode target = null;
        for (MethodNode method : node.methods) {
            if ((method.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) != Opcodes.ACC_PRIVATE) {
                continue;
            }
            boolean matches = method.desc.endsWith(";Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V")
                        && Type.getArgumentTypes(method.desc).length == 5 && literal(method, APOLLO);
            if (matches) {
                if (target != null) {
                    throw new IllegalStateException("ambiguous Lunar method");
                }
                target = method;
            }
        }
        if (target == null) {
            throw new IllegalStateException("unrecognized Lunar method");
        }
        return target;
    }

    // Ignore only explicit inventory-mod.enabled=false. Preserve resets and all other options.
    private static void keepLocalSettings(MethodNode target) {
        InsnList code = new InsnList();
        LabelNode original = new LabelNode();
        code.add(new FieldInsnNode(Opcodes.GETSTATIC, "java/lang/Boolean", "FALSE", "Ljava/lang/Boolean;"));
        code.add(new VarInsnNode(Opcodes.ALOAD, 4));
        code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "equals", "(Ljava/lang/Object;)Z", false));
        code.add(new JumpInsnNode(Opcodes.IFEQ, original));
        compare(code, 3, "enabled");
        code.add(new JumpInsnNode(Opcodes.IFEQ, original));
        compare(code, 2, "inventory-mod");
        code.add(new JumpInsnNode(Opcodes.IFEQ, original));
        code.add(new InsnNode(Opcodes.RETURN));
        insertBeforeOriginal(target, code, original);
    }

    private static void compare(InsnList code, int slot, String expected) {
        code.add(new LdcInsnNode(expected));
        code.add(new VarInsnNode(Opcodes.ALOAD, slot));
        code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equalsIgnoreCase",
                "(Ljava/lang/String;)Z", false));
    }

    private static void insertBeforeOriginal(MethodNode target, InsnList code, LabelNode original) {
        code.add(original);
        code.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        target.instructions.insert(code);
    }

    private static boolean contains(byte[] bytes, String ascii) {
        outer: for (int i = 0; i <= bytes.length - ascii.length(); i++) {
            if (bytes[i] != ascii.charAt(0)) {
                continue;
            }
            for (int j = 1; j < ascii.length(); j++) {
                if (bytes[i + j] != ascii.charAt(j)) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean literal(MethodNode method, String value) {
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof LdcInsnNode && value.equals(((LdcInsnNode) insn).cst)) {
                return true;
            }
        }
        return false;
    }
}
