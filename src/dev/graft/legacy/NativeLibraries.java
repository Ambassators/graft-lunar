package dev.graft.legacy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;

/** The renderer and timing JNI classes share one library per class loader. */
final class NativeLibraries {
	static {
		// Built from native/ (tools/build-native.sh). There is a second version, starr's own, which is installed by hand in
		// Application Support and is then the one loaded. -Dgraft.metalbridge=<file> loads that file instead of either.
		String other = System.getProperty("graft.metalbridge");
		if (other != null) {
			System.load(Paths.get(other).toAbsolutePath().toString());
		} else {
			load("metalbridge.dylib");
		}
	}

	private NativeLibraries() {
	}

	/** Calling this method triggers Java's thread-safe class initialization exactly once. */
	static void ensureLoaded() {
	}

	private static void load(String name) {
		Path dir = Paths.get(System.getProperty("user.home"), "Library", "Application Support", "Graft", "natives");
		Path library = dir.resolve(name);
		// An existing file is loaded as is, so it can be replaced by hand; only a missing one is extracted from the JAR.
		if (Files.notExists(library, LinkOption.NOFOLLOW_LINKS)) {
			try (InputStream bundled = NativeLibraries.class.getResourceAsStream("/natives/" + name)) {
				if (bundled == null) {
					throw new IOException("Missing bundled library " + name);
				}
				Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
				install(library, bundled);
			} catch (IOException e) {
				throw new IllegalStateException("Graft: " + e.getMessage(), e);
			}
		}
		System.load(library.toAbsolutePath().toString());
	}

	private static void install(Path library, InputStream bundled) throws IOException {
		// Publish a complete file in one step, even when two instances launch together.
		Path staging = Files.createTempFile(library.getParent(), "." + library.getFileName(), ".part");
		try {
			Files.copy(bundled, staging, StandardCopyOption.REPLACE_EXISTING);
			try {
				Files.createLink(library, staging);
			} catch (FileAlreadyExistsException otherLaunch) {
				// Another launch installed it first.
			}
		} finally {
			Files.deleteIfExists(staging);
		}
	}
}
