package dev.graft.bridge;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Graft's frame number, for the threads that only watch the game. */
final class FrameCounter {
    private static final String RENDERER = "dev.graft.legacy.MGL";

    private FrameCounter() {
    }

    /**
     * The counter, or null while the game has not started the renderer. The class is loaded long before that, and
     * reading a field of a class that is only loaded initializes it on the reading thread: the renderer then belongs to
     * the wrong thread, and the game crashes in its first frame (objc_autoreleasePoolPop of another thread's pool).
     */
    static Field find(Instrumentation instrumentation) throws Exception {
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (RENDERER.equals(loaded.getName()) && initialized(loaded)) {
                Field field = loaded.getDeclaredField("frameNumber");
                field.setAccessible(true);
                return field;
            }
        }
        return null;
    }

    /** Asks without causing it. When that is not possible the answer is no, and nothing is watched. */
    static boolean initialized(Class<?> type) {
        try {
            Class<?> unsafe = Class.forName("sun.misc.Unsafe");
            Field instance = unsafe.getDeclaredField("theUnsafe");
            instance.setAccessible(true);
            Method waiting = unsafe.getMethod("shouldBeInitialized", Class.class);
            return !((Boolean)waiting.invoke(instance.get(null), type)).booleanValue();
        }
        catch (Throwable unavailable) {
            return false;
        }
    }
}
