package dev.graft.bridge;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Lets Forge 1.8.x's client handshake survive a server that restarts it early.
 *
 * <p>Forge's client only accepts a {@code HandshakeReset} once its handshake is
 * {@code DONE}. Some networks send a {@code ServerHello} to a Forge client on a
 * backend that never finishes the handshake (the client answers with its mod
 * list and then waits for the server's), and reset it on the next server
 * switch. Forge then casts the reset to the message it was waiting for, throws
 * {@code ClassCastException} and drops the connection.
 *
 * <p>The states that cast their message without looking at it get a check in
 * front: a reset goes back to {@code HELLO}, and a new {@code ServerHello}
 * while waiting is answered the way {@code HELLO} answers it. Nothing else
 * about the handshake changes; the client still sends its real mod list.
 */
final class FmlHandshakeFix implements ClassFileTransformer {
    private static final String PACKAGE = "net/minecraftforge/fml/common/network/handshake/";
    private static final String STATE = PACKAGE + "FMLHandshakeClientState";
    private static final String STATE_PREFIX = STATE + "$";
    private static final String MESSAGE = PACKAGE + "FMLHandshakeMessage";
    private static final String RESET = MESSAGE + "$HandshakeReset";
    private static final String SERVER_HELLO = MESSAGE + "$ServerHello";
    private static final String MOD_LIST = MESSAGE + "$ModList";
    private static final String REGISTRY_DATA = MESSAGE + "$RegistryData";
    private static final String ACCEPT = "accept";
    private static final String ACCEPT_DESC = "(Lio/netty/channel/ChannelHandlerContext;L" + MESSAGE + ";)L" + STATE + ";";
    private static final String ACCEPT_ERASED = "(Lio/netty/channel/ChannelHandlerContext;L" + MESSAGE
            + ";)Ljava/lang/Object;";

    /** What the state casts its message to, which decides the check it gets. */
    private enum Kind { NONE, HELLO, WAITING }

    private FmlHandshakeFix() {
    }

    static void install(Instrumentation instrumentation) {
        instrumentation.addTransformer(new FmlHandshakeFix(), false);
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (className == null || classBeingRedefined != null || !className.startsWith(STATE_PREFIX)) {
            return null;
        }
        try {
            final Kind kind = kindOf(classfileBuffer);
            if (kind == Kind.NONE) {
                return null;
            }
            ClassReader reader = new ClassReader(classfileBuffer);
            final boolean frames = (reader.readUnsignedShort(6) & 0xFFFF) >= 50;
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                                 String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (method == null || !ACCEPT.equals(name) || !ACCEPT_DESC.equals(descriptor)) {
                        return method;
                    }
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            // if (message instanceof HandshakeReset) return HELLO;
                            Label notReset = new Label();
                            super.visitVarInsn(Opcodes.ALOAD, 2);
                            super.visitTypeInsn(Opcodes.INSTANCEOF, RESET);
                            super.visitJumpInsn(Opcodes.IFEQ, notReset);
                            super.visitFieldInsn(Opcodes.GETSTATIC, STATE, "HELLO", "L" + STATE + ";");
                            super.visitInsn(Opcodes.ARETURN);
                            super.visitLabel(notReset);
                            if (frames) {
                                super.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                            }
                            if (kind != Kind.WAITING) {
                                // Keeps the next frame of the original code off this offset.
                                super.visitInsn(Opcodes.NOP);
                                return;
                            }
                            // if (message instanceof ServerHello) return HELLO.accept(context, message);
                            Label notHello = new Label();
                            super.visitVarInsn(Opcodes.ALOAD, 2);
                            super.visitTypeInsn(Opcodes.INSTANCEOF, SERVER_HELLO);
                            super.visitJumpInsn(Opcodes.IFEQ, notHello);
                            super.visitFieldInsn(Opcodes.GETSTATIC, STATE, "HELLO", "L" + STATE + ";");
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitVarInsn(Opcodes.ALOAD, 2);
                            super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STATE, ACCEPT, ACCEPT_ERASED, false);
                            super.visitTypeInsn(Opcodes.CHECKCAST, STATE);
                            super.visitInsn(Opcodes.ARETURN);
                            super.visitLabel(notHello);
                            if (frames) {
                                super.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                            }
                            super.visitInsn(Opcodes.NOP);
                        }
                    };
                }
            }, 0);
            AgentLog.log("forge handshake: " + className.substring(PACKAGE.length())
                    + " now accepts a handshake reset" + (kind == Kind.WAITING ? " and a repeated server hello" : ""));
            return writer.toByteArray();
        }
        catch (Throwable error) {
            AgentLog.log("forge handshake: left " + className + " alone: " + error);
            return null;
        }
    }

    private static Kind kindOf(byte[] classBytes) {
        final Kind[] kind = {Kind.NONE};
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                if (!ACCEPT.equals(name) || !ACCEPT_DESC.equals(descriptor)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == Opcodes.INSTANCEOF && RESET.equals(type)) {
                            // This state already handles a reset itself.
                            kind[0] = null;
                        }
                        if (opcode != Opcodes.CHECKCAST || kind[0] == null) {
                            return;
                        }
                        if (MOD_LIST.equals(type) || REGISTRY_DATA.equals(type)) {
                            kind[0] = Kind.WAITING;
                        }
                        else if (SERVER_HELLO.equals(type) && kind[0] == Kind.NONE) {
                            kind[0] = Kind.HELLO;
                        }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return kind[0] == null ? Kind.NONE : kind[0];
    }
}
