package dev.graft.bridge;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Experimental glue between the Graft Metal renderer and Lunar Client.
 *
 * <p>Graft (a third-party Forge coremod, not part of this project) replaces
 * Minecraft's OpenGL rendering with Metal and never creates an OpenGL context.
 * It rewrites Minecraft's own classes to call its renderer, and for Lunar
 * Client, whose own code also calls LWJGL, it has a mode that rewrites the
 * LWJGL classes themselves into forwarders
 * ({@code GlTransformer.forwardLwjgl}). That only works if Lunar's class
 * loader hands LWJGL classes to Forge's transformers. The current Lunar build
 * does not, so Lunar's code reaches the real LWJGL, finds no OpenGL context
 * and the game crashes.
 *
 * <p>This agent can see every class as it is defined and can redefine loaded
 * ones, so it applies Graft's own forwarding where Lunar's loader does not:
 * to LWJGL classes that are already loaded when Graft appears, and to any
 * that load afterwards. It does nothing unless Graft is installed.
 */
final class GraftBridge implements ClassFileTransformer {
    private static final String GRAFT_TRANSFORMER = "dev/graft/legacy/GlTransformer";
    private static final String GRAFT_TRANSFORMER_NAME = "dev.graft.legacy.GlTransformer";
    private static final String LWJGL_PREFIX = "org/lwjgl/";

    private final Instrumentation instrumentation;
    private final AtomicBoolean started = new AtomicBoolean();
    private static volatile boolean graftPresent;

    /**
     * Whether this game has Graft. Lunar only loads it with Forge, while the agent runs in every launch of the profile.
     * Graft rewrites the game's classes itself, so its transformer is there before the first of them.
     */
    static boolean graftPresent() {
        return graftPresent;
    }

    /** Graft's {@code forwardLwjgl(String, byte[])}, once Graft is ready. */
    private volatile Method forward;
    private volatile ClassLoader graftLoader;
    private int loadTimeForwards;
    /** Graft's {@code target(String)}: which Graft class stands in for an LWJGL class. */
    private Method targetOf;
    /** Graft class internal name to the {@code name + descriptor} of every method it implements. */
    private Map<String, Set<String>> targets;
    /** LWJGL methods Graft wants left alone. */
    private Set<String> keep;

    private static final String GRAFT_GL = "dev/graft/legacy/MGL";
    private static final String GRAFT_PROGRAMS = "dev/graft/legacy/Programs";

    /**
     * LWJGL functions Lunar Client hooks (a Mixin {@code @Inject} at the head of
     * each) to keep its own record of the OpenGL state. Lunar reads that record
     * to decide what to switch back after one of its draws, so the hooks have to
     * run for every call, whoever makes it. See {@link #routeGraftThroughLwjgl}.
     */
    private static final Map<String, Set<String>> LUNAR_HOOKS = new HashMap<String, Set<String>>();
    /** Every hooked {@code name + descriptor}, mapped to the LWJGL class that carries the hook. */
    private static final Map<String, String> LUNAR_HOOK_OWNERS = new HashMap<String, String>();
    private static final String GRAFT_IMPL_SUFFIX = "$graft";

    static {
        LUNAR_HOOKS.put("org/lwjgl/opengl/GL11", new HashSet<String>(Arrays.asList(
                "glShadeModel(I)V", "glAlphaFunc(IF)V", "glEnable(I)V", "glDisable(I)V", "glColorMask(ZZZZ)V",
                "glDepthMask(Z)V", "glDepthFunc(I)V", "glLineWidth(F)V", "glBlendFunc(II)V")));
        LUNAR_HOOKS.put("org/lwjgl/opengl/GL13", new HashSet<String>(Arrays.asList("glActiveTexture(I)V")));
        LUNAR_HOOKS.put("org/lwjgl/opengl/GL14", new HashSet<String>(Arrays.asList("glBlendFuncSeparate(IIII)V")));
        for (Map.Entry<String, Set<String>> entry : LUNAR_HOOKS.entrySet()) {
            for (String method : entry.getValue()) {
                LUNAR_HOOK_OWNERS.put(method, entry.getKey());
            }
        }
    }

    /** The hooked functions Graft's renderer class was given a {@code $graft} implementation for. */
    private volatile Set<String> routed = new HashSet<String>();

    private GraftBridge(Instrumentation instrumentation) {
        this.instrumentation = instrumentation;
    }

    static void install(Instrumentation instrumentation) {
        instrumentation.addTransformer(new GraftBridge(instrumentation), false);
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (className == null || loader == null) {
            return null;
        }
        if (GRAFT_TRANSFORMER.equals(className) && classBeingRedefined == null) {
            graftPresent = true;
            if (this.started.compareAndSet(false, true)) {
                // Graft's transformer is being defined right now, on this
                // thread. The forwarding needs that class finished, so it runs
                // on another thread, which simply waits for the definition.
                final ClassLoader graft = loader;
                Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        GraftBridge.this.forwardLoadedLwjgl(graft);
                    }
                }, "Graft bridge");
                worker.setDaemon(true);
                worker.start();
            }
            return null;
        }
        if (GRAFT_GL.equals(className) && classBeingRedefined == null && isLunarLoader(loader)) {
            try {
                return this.routeGraftThroughLwjgl(classfileBuffer);
            }
            catch (Throwable error) {
                AgentLog.log("graft bridge: could not route Graft through Lunar's hooks: " + rootCause(error));
                return null;
            }
        }
        Method forwarder = this.forward;
        if (forwarder == null || classBeingRedefined != null || loader != this.graftLoader
                || !className.startsWith(LWJGL_PREFIX)) {
            return null;
        }
        // An LWJGL class loading after Graft is ready: forward it as it is defined.
        try {
            byte[] current = classfileBuffer;
            // Graft's own forwarding covers the window, keyboard and mouse.
            byte[] viaGraft = (byte[])forwarder.invoke(null, className.replace('/', '.'), current);
            if (viaGraft != null) {
                current = viaGraft;
            }
            // Graft expects every caller of the OpenGL classes to be rewritten
            // instead. Lunar's own classes are not, so redirect inside LWJGL.
            byte[] viaBridge = this.forwardGl(className, current);
            if (viaBridge != null) {
                current = viaBridge;
            }
            if (current == classfileBuffer) {
                return null;
            }
            if (++this.loadTimeForwards <= 80) {
                AgentLog.log("graft bridge: forwarded " + className + " at load");
            }
            return current;
        }
        catch (Throwable error) {
            AgentLog.log("graft bridge: could not forward " + className + " at load: " + rootCause(error));
            return null;
        }
    }

    private void forwardLoadedLwjgl(ClassLoader loader) {
        try {
            Class<?> transformer = Class.forName(GRAFT_TRANSFORMER_NAME, true, loader);
            Method forwarder = transformer.getDeclaredMethod("forwardLwjgl", String.class, byte[].class);
            forwarder.setAccessible(true);
            AgentLog.log("graft bridge: Graft detected in " + loader + " (METAL=" + flag(transformer, "METAL")
                    + ", LUNAR=" + flag(transformer, "LUNAR") + ")");
            if (!Boolean.TRUE.equals(flag(transformer, "METAL"))) {
                AgentLog.log("graft bridge: Graft's Metal renderer is off; leaving LWJGL alone");
                return;
            }

            int redefined = 0;
            int unchanged = 0;
            int failed = 0;
            for (Class<?> loaded : this.instrumentation.getAllLoadedClasses()) {
                if (loaded.getClassLoader() != loader || !loaded.getName().startsWith("org.lwjgl.")
                        || loaded.isArray() || !this.instrumentation.isModifiableClass(loaded)) {
                    continue;
                }
                try {
                    byte[] original = this.classBytes(loaded);
                    if (original == null) {
                        ++failed;
                        AgentLog.log("graft bridge: no class bytes for " + loaded.getName());
                        continue;
                    }
                    byte[] forwarded = (byte[])forwarder.invoke(null, loaded.getName(), original);
                    if (forwarded == null || forwarded == original) {
                        ++unchanged;
                        continue;
                    }
                    this.instrumentation.redefineClasses(new ClassDefinition(loaded, forwarded));
                    ++redefined;
                    AgentLog.log("graft bridge: forwarded " + loaded.getName());
                }
                catch (Throwable error) {
                    ++failed;
                    AgentLog.log("graft bridge: could not forward " + loaded.getName() + ": " + rootCause(error));
                }
            }
            Method target = transformer.getDeclaredMethod("target", String.class);
            target.setAccessible(true);
            Field targetsField = transformer.getDeclaredField("TARGETS");
            targetsField.setAccessible(true);
            Field keepField = transformer.getDeclaredField("KEEP_LWJGL");
            keepField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, Set<String>> targetMethods = (Map<String, Set<String>>)targetsField.get(null);
            @SuppressWarnings("unchecked")
            Set<String> kept = (Set<String>)keepField.get(null);
            this.targetOf = target;
            this.targets = targetMethods;
            this.keep = kept;
            // From here on, LWJGL classes that load later are forwarded as they are defined.
            this.graftLoader = loader;
            this.forward = forwarder;
            AgentLog.log("graft bridge: already-loaded LWJGL classes: " + redefined + " forwarded, "
                    + unchanged + " not targeted by Graft, " + failed + " failed");
        }
        catch (Throwable error) {
            AgentLog.log("graft bridge failed", error);
        }
    }

    private static boolean isLunarLoader(ClassLoader loader) {
        return loader.getClass().getName().startsWith("com.moonsworth.");
    }

    /**
     * Makes Graft's renderer class reach Lunar's state hooks.
     *
     * <p>Graft rewrites Minecraft's classes to call its renderer directly, so
     * those calls never pass through LWJGL, and Lunar's hooks in LWJGL never
     * see them. Each hooked function of the renderer class is renamed to
     * {@code name$graft} and replaced by a stub that calls the LWJGL function
     * of the same name; {@link #forwardGl} then leaves Lunar's hook at the
     * head of that LWJGL function and sends the rest to {@code name$graft}.
     * Either way in, a call runs the hook once and then Graft's code.
     */
    private byte[] routeGraftThroughLwjgl(byte[] classBytes) {
        final Set<String> renamed = new HashSet<String>();
        ClassReader reader = new ClassReader(classBytes);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                int required = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
                String key = name + descriptor;
                if ((access & required) == required && LUNAR_HOOK_OWNERS.containsKey(key)) {
                    renamed.add(key);
                    return super.visitMethod(access, name + GRAFT_IMPL_SUFFIX, descriptor, signature, exceptions);
                }
                return super.visitMethod(access, name, descriptor, signature, exceptions);
            }

            @Override
            public void visitEnd() {
                for (String key : renamed) {
                    String name = key.substring(0, key.indexOf('('));
                    String descriptor = key.substring(key.indexOf('('));
                    MethodVisitor stub = super.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                            name, descriptor, null, null);
                    stub.visitCode();
                    int slot = 0;
                    for (Type argument : Type.getArgumentTypes(descriptor)) {
                        stub.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), slot);
                        slot += argument.getSize();
                    }
                    stub.visitMethodInsn(Opcodes.INVOKESTATIC, LUNAR_HOOK_OWNERS.get(key), name, descriptor, false);
                    stub.visitInsn(Opcodes.RETURN);
                    stub.visitMaxs(0, 0);
                    stub.visitEnd();
                }
                super.visitEnd();
            }
        }, 0);
        byte[] result = writer.toByteArray();
        this.routed = renamed;
        AgentLog.log("graft bridge: routed " + renamed.size() + " of " + LUNAR_HOOK_OWNERS.size()
                + " hooked functions of Graft's renderer through LWJGL");
        return result;
    }

    /** The hooked methods of an LWJGL class that still begin the way LWJGL generates them. */
    private static Set<String> methodsWithCapabilityLookup(byte[] classBytes, final Set<String> wanted) {
        final Set<String> found = new HashSet<String>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                final String key = name + descriptor;
                if (!wanted.contains(key)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method, String type, boolean itf) {
                        if (isCapabilityLookup(opcode, owner, method)) {
                            found.add(key);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return found;
    }

    private static boolean isCapabilityLookup(int opcode, String owner, String method) {
        return opcode == Opcodes.INVOKESTATIC && "org/lwjgl/opengl/GLContext".equals(owner)
                && "getCapabilities".equals(method);
    }

    /**
     * Rewrites the public static methods of an LWJGL OpenGL/input class so
     * each calls Graft's method of the same name and signature. A method
     * Graft does not implement becomes a logged no-op, which is what Graft
     * does for such calls at rewritten call sites; left alone it would reach
     * native OpenGL and throw for want of a context.
     *
     * @return the rewritten class, or null when the class is not one Graft stands in for
     */
    private byte[] forwardGl(String internalName, byte[] classBytes) throws Exception {
        if (!internalName.startsWith("org/lwjgl/opengl/") && !internalName.startsWith("org/lwjgl/input/")) {
            return null;
        }
        final String target = (String)this.targetOf.invoke(null, internalName);
        if (target == null) {
            return null;
        }
        final Set<String> primary = this.targets.get(target);
        final Set<String> programs = GRAFT_GL.equals(target) ? this.targets.get(GRAFT_PROGRAMS) : null;
        final Set<String> kept = this.keep;
        final String simpleName = internalName.substring(internalName.lastIndexOf('/') + 1);
        // Hooked functions keep whatever Lunar injected ahead of LWJGL's own
        // first instruction (the capability lookup) and then call Graft.
        final Set<String> hooked = new HashSet<String>();
        Set<String> candidates = LUNAR_HOOKS.get(internalName);
        if (candidates != null) {
            for (String key : methodsWithCapabilityLookup(classBytes, candidates)) {
                if (this.routed.contains(key)) {
                    hooked.add(key);
                }
            }
        }
        final List<String> keptHooks = new ArrayList<String>();
        ClassReader reader = new ClassReader(classBytes);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                int required = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
                String key = name + descriptor;
                if ((access & required) != required || name.startsWith("<") || kept != null && kept.contains(key)) {
                    return super.visitMethod(access, name, descriptor, signature, exceptions);
                }
                String owner = primary != null && primary.contains(key) ? target
                        : programs != null && programs.contains(key) ? GRAFT_PROGRAMS : null;
                if (hooked.contains(key) && GRAFT_GL.equals(owner)) {
                    final String hookedName = name;
                    final String hookedDescriptor = descriptor;
                    final MethodVisitor out = super.visitMethod(access, name, descriptor, signature, exceptions);
                    return new MethodVisitor(Opcodes.ASM9) {
                        private boolean cut;
                        private int injected;

                        @Override
                        public void visitMethodInsn(int opcode, String insnOwner, String insnName,
                                                    String insnDescriptor, boolean itf) {
                            if (this.cut) {
                                return;
                            }
                            if (!isCapabilityLookup(opcode, insnOwner, insnName)) {
                                ++this.injected;
                                out.visitMethodInsn(opcode, insnOwner, insnName, insnDescriptor, itf);
                                return;
                            }
                            this.cut = true;
                            int slot = 0;
                            for (Type argument : Type.getArgumentTypes(hookedDescriptor)) {
                                out.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), slot);
                                slot += argument.getSize();
                            }
                            out.visitMethodInsn(Opcodes.INVOKESTATIC, GRAFT_GL, hookedName + GRAFT_IMPL_SUFFIX,
                                    hookedDescriptor, false);
                            out.visitInsn(Opcodes.RETURN);
                            keptHooks.add(hookedName + "(" + this.injected + ")");
                        }

                        @Override
                        public void visitCode() {
                            out.visitCode();
                        }

                        @Override
                        public void visitInsn(int opcode) {
                            if (!this.cut) {
                                out.visitInsn(opcode);
                            }
                        }

                        @Override
                        public void visitIntInsn(int opcode, int operand) {
                            if (!this.cut) {
                                out.visitIntInsn(opcode, operand);
                            }
                        }

                        @Override
                        public void visitVarInsn(int opcode, int varIndex) {
                            if (!this.cut) {
                                out.visitVarInsn(opcode, varIndex);
                            }
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                            if (!this.cut) {
                                out.visitTypeInsn(opcode, type);
                            }
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String fieldOwner, String fieldName, String fieldType) {
                            if (!this.cut) {
                                out.visitFieldInsn(opcode, fieldOwner, fieldName, fieldType);
                            }
                        }

                        @Override
                        public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
                            if (!this.cut) {
                                out.visitJumpInsn(opcode, label);
                            }
                        }

                        @Override
                        public void visitLabel(org.objectweb.asm.Label label) {
                            // Labels after the cut may still be jump targets of the kept part.
                            out.visitLabel(label);
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                            if (!this.cut) {
                                out.visitLdcInsn(value);
                            }
                        }

                        @Override
                        public void visitIincInsn(int varIndex, int increment) {
                            if (!this.cut) {
                                out.visitIincInsn(varIndex, increment);
                            }
                        }

                        @Override
                        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
                            if (!this.cut) {
                                out.visitFrame(type, numLocal, local, numStack, stack);
                            }
                        }

                        @Override
                        public void visitMaxs(int maxStack, int maxLocals) {
                            out.visitMaxs(maxStack, maxLocals);
                        }

                        @Override
                        public void visitEnd() {
                            out.visitEnd();
                        }
                    };
                }
                MethodVisitor method = super.visitMethod(access & ~Opcodes.ACC_NATIVE,
                        name, descriptor, signature, exceptions);
                method.visitCode();
                Type returnType = Type.getReturnType(descriptor);
                if (owner != null) {
                    int slot = 0;
                    for (Type argument : Type.getArgumentTypes(descriptor)) {
                        method.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), slot);
                        slot += argument.getSize();
                    }
                    method.visitMethodInsn(Opcodes.INVOKESTATIC, owner, name, descriptor, false);
                } else {
                    method.visitLdcInsn(simpleName + "." + key);
                    method.visitMethodInsn(Opcodes.INVOKESTATIC, GRAFT_GL, "unsupported",
                            "(Ljava/lang/String;)V", false);
                    switch (returnType.getSort()) {
                        case Type.VOID: break;
                        case Type.LONG: method.visitInsn(Opcodes.LCONST_0); break;
                        case Type.FLOAT: method.visitInsn(Opcodes.FCONST_0); break;
                        case Type.DOUBLE: method.visitInsn(Opcodes.DCONST_0); break;
                        case Type.ARRAY:
                        case Type.OBJECT: method.visitInsn(Opcodes.ACONST_NULL); break;
                        default: method.visitInsn(Opcodes.ICONST_0); break;
                    }
                }
                method.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
                method.visitMaxs(0, 0);
                method.visitEnd();
                return null;
            }
        }, 0);
        if (!keptHooks.isEmpty()) {
            AgentLog.log("graft bridge: kept the code ahead of LWJGL's own in " + simpleName + " " + keptHooks
                    + " (instructions kept in brackets)");
        }
        return writer.toByteArray();
    }

    private static Object flag(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(null);
        }
        catch (Throwable unavailable) {
            return "?";
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** The class file of a loaded class, captured through a no-op retransformation. */
    private byte[] classBytes(final Class<?> target) {
        final byte[][] captured = new byte[1][];
        ClassFileTransformer capture = new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                if (classBeingRedefined == target && classfileBuffer != null) {
                    captured[0] = classfileBuffer.clone();
                }
                return null;
            }
        };
        this.instrumentation.addTransformer(capture, true);
        try {
            this.instrumentation.retransformClasses(target);
        }
        catch (Throwable error) {
            return null;
        }
        finally {
            this.instrumentation.removeTransformer(capture);
        }
        return captured[0];
    }
}
