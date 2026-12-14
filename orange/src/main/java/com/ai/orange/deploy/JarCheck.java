package com.ai.orange.deploy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * What the one file that crosses back from a deploy's build container must be before orange keeps it (R7 spec §5.4):
 * a regular file (never a link), at most {@value #MAX_MB} MB, a zip with {@code BOOT-INF/} and
 * {@code META-INF/MANIFEST.MF}: a Spring Boot jar.
 */
public final class JarCheck {

    static final int MAX_MB = 300;
    /** The largest jar orange keeps. */
    public static final long MAX_BYTES = MAX_MB * 1024L * 1024;
    static final String BOOT_INF = "BOOT-INF/";
    static final String MANIFEST = "META-INF/MANIFEST.MF";

    private JarCheck() {}

    /** Why {@code jar} is refused; empty when it is a boot jar orange keeps. */
    public static Optional<String> check(Path jar) {
        if (!Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) return Optional.of("not a file: " + jar.getFileName());
        try {
            long size = Files.size(jar);
            if (size > MAX_BYTES) return Optional.of("too large: " + size + " bytes, at most " + MAX_MB + " MB");
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                boolean bootInf = false;
                boolean manifest = false;
                for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                    ZipEntry e = entries.nextElement();
                    bootInf |= e.getName().startsWith(BOOT_INF);
                    manifest |= e.getName().equals(MANIFEST);
                }
                if (!bootInf) return Optional.of("not a boot jar: it has no " + BOOT_INF);
                if (!manifest) return Optional.of("not a boot jar: it has no " + MANIFEST);
                return Optional.empty();
            }
        } catch (ZipException e) {
            return Optional.of("not a zip: " + e.getMessage());
        } catch (IOException e) {
            return Optional.of("could not be read: " + e.getMessage());
        }
    }

    /** The file's SHA-256, in lower-case hex. */
    public static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
