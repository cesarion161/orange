package com.ai.orange.images;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.SortedMap;

/**
 * Writes a build context as a POSIX ustar archive: regular files only, uid and gid 0, mtime 0, mode
 * {@code 0644} or {@code 0755}; a name over 100 bytes goes in a PAX extended header. The same files
 * always give the same bytes.
 */
public final class Tar {

    private static final int BLOCK = 512;

    private Tar() {}

    /** One file: its bytes in memory, or a regular file on disk that is opened without following links. */
    public record Entry(byte[] bytes, Path file, long size, boolean executable, byte[] sha256) {

        public static Entry of(byte[] bytes) {
            return new Entry(bytes, null, bytes.length, false, null);
        }

        public static Entry ofFile(Path file, long size, boolean executable) {
            return new Entry(null, file, size, executable, null);
        }

        /** A file whose bytes must still hash to {@code sha256} when they are written. */
        public static Entry ofFile(Path file, long size, boolean executable, byte[] sha256) {
            return new Entry(null, file, size, executable, sha256);
        }
    }

    public static void write(OutputStream out, SortedMap<String, Entry> files) throws IOException {
        for (var e : files.entrySet()) {
            String name = e.getKey();
            Entry entry = e.getValue();
            byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
            if (nameBytes.length > 100) {
                byte[] pax = paxRecord("path", name);
                out.write(header("PaxHeader/" + shortName(name), pax.length, 0644, 'x'));
                out.write(pax);
                pad(out, pax.length);
            }
            out.write(header(name, entry.size(), entry.executable() ? 0755 : 0644, '0'));
            long written;
            if (entry.bytes() != null) {
                out.write(entry.bytes());
                written = entry.bytes().length;
            } else {
                written = 0;
                MessageDigest md = entry.sha256() == null ? null : sha256();
                try (InputStream in = Files.newInputStream(entry.file(), LinkOption.NOFOLLOW_LINKS, StandardOpenOption.READ)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        written += n;
                        if (written > entry.size()) break;
                        out.write(buf, 0, n);
                        if (md != null) md.update(buf, 0, n);
                    }
                }
                if (md != null && written == entry.size() && !MessageDigest.isEqual(md.digest(), entry.sha256())) {
                    throw new IOException(name + " changed after it was hashed");
                }
            }
            if (written != entry.size()) throw new IOException(name + " changed while the context was written");
            pad(out, written);
        }
        out.write(new byte[BLOCK * 2]);
        out.flush();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String shortName(String name) {
        String s = name.substring(name.lastIndexOf('/') + 1);
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    private static byte[] paxRecord(String key, String value) {
        byte[] body = (" " + key + "=" + value + "\n").getBytes(StandardCharsets.UTF_8);
        int len = body.length + 1;
        while (Integer.toString(len).length() + body.length != len) len = Integer.toString(len).length() + body.length;
        return (len + new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
    }

    private static void pad(OutputStream out, long size) throws IOException {
        int rest = (int) (size % BLOCK);
        if (rest != 0) out.write(new byte[BLOCK - rest]);
    }

    private static byte[] header(String name, long size, int mode, char type) {
        byte[] h = new byte[BLOCK];
        byte[] n = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(n, 0, h, 0, Math.min(n.length, 100));
        octal(h, 100, 8, mode);
        octal(h, 108, 8, 0);
        octal(h, 116, 8, 0);
        octal(h, 124, 12, size);
        octal(h, 136, 12, 0);
        Arrays.fill(h, 148, 156, (byte) ' ');
        h[156] = (byte) type;
        System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, h, 257, 6);
        h[263] = '0';
        h[264] = '0';
        long sum = 0;
        for (byte b : h) sum += b & 0xff;
        String c = String.format("%06o", sum);
        System.arraycopy(c.getBytes(StandardCharsets.US_ASCII), 0, h, 148, 6);
        h[154] = 0;
        h[155] = ' ';
        return h;
    }

    private static void octal(byte[] h, int off, int len, long value) {
        String s = String.format("%0" + (len - 1) + "o", value);
        if (s.length() > len - 1) throw new IllegalArgumentException("too large for a tar header: " + value);
        System.arraycopy(s.getBytes(StandardCharsets.US_ASCII), 0, h, off, s.length());
    }
}
