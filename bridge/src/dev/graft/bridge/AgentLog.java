package dev.graft.bridge;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * Minimal logger for the bridge agent.
 *
 * <p>Lines go to standard output (so they show up in the launcher log) and to
 * {@code <game dir>/graft-bridge/graft-bridge.log}. JDK-only on purpose: this class is
 * loaded by both the system class loader and Forge's class loader.
 */
public final class AgentLog {
    private static final String DIRECTORY_PROPERTY = "graft.bridge.logDir";
    private static final Object LOCK = new Object();

    private AgentLog() {
    }

    public static File logFile() {
        String configured = System.getProperty(DIRECTORY_PROPERTY);
        File directory = configured == null || configured.trim().isEmpty()
                ? new File(System.getProperty("user.dir", "."), "graft-bridge")
                : new File(configured.trim());
        return new File(directory, "graft-bridge.log");
    }

    public static void log(String message) {
        String timestamp;
        try {
            timestamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date());
        }
        catch (Throwable unavailable) {
            timestamp = Long.toString(System.currentTimeMillis());
        }
        String line = timestamp + " [graft-bridge] " + message;
        try {
            System.out.println(line);
        }
        catch (Throwable unavailable) {
            // The game replaces System.out; a class transformer that logs must not fail because of that.
        }
        synchronized (LOCK) {
            try {
                File file = logFile();
                File directory = file.getParentFile();
                if (directory != null && !directory.isDirectory()) {
                    directory.mkdirs();
                }
                try (Writer writer = new OutputStreamWriter(
                        new FileOutputStream(file, true), StandardCharsets.UTF_8)) {
                    writer.write(line);
                    writer.write(System.lineSeparator());
                }
            }
            catch (Throwable ignored) {
                // Logging must never break the game; stdout already has the line.
            }
        }
    }

    public static void log(String message, Throwable error) {
        StringWriter buffer = new StringWriter();
        error.printStackTrace(new PrintWriter(buffer));
        log(message + ": " + buffer.toString().trim());
    }
}
