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

    /**
     * Unpacks an archive {@link #write} wrote into {@code dir}: regular files and PAX path records only,
     * every name relative and inside {@code dir}. Anything else is refused.
     *
     * @throws IOException when the stream breaks off, or holds what {@link #write} never writes
     */
    public static void extract(InputStream in, Path dir) throws IOException {
        Path root = dir.toAbsolutePath().normalize();
        Files.createDirectories(root);
        String paxPath = null;
        byte[] header = new byte[BLOCK];
        while (true) {
            readFully(in, header);
            if (isZero(header)) return;
            char type = (char) header[156];
            long size = parseOctal(header, 124, 12);
            if (type == 'x') {
                byte[] pax = new byte[Math.toIntExact(size)];
                readFully(in, pax);
                skip(in, padding(size));
                paxPath = paxPath(pax);
                continue;
            }
            if (type != '0' && type != 0) throw new IOException("not a regular file in the context: type " + type);
            String name = paxPath != null ? paxPath : cString(header, 0, 100);
            paxPath = null;
            Path target = root.resolve(name).normalize();
            if (name.isEmpty() || name.startsWith("/") || !target.startsWith(root) || target.equals(root)) {
                throw new IOException("a context path outside the context: " + name);
            }
            Files.createDirectories(target.getParent());
            try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buf = new byte[64 * 1024];
                long left = size;
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) throw new IOException("the context ended inside " + name);
                    out.write(buf, 0, n);
                    left -= n;
                }
            }
            if ((parseOctal(header, 100, 8) & 0100) != 0) target.toFile().setExecutable(true, false);
            skip(in, padding(size));
        }
    }

    private static void readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) throw new IOException("the context ended before its end");
            off += n;
        }
    }

    private static void skip(InputStream in, long n) throws IOException {
        if (n > 0) readFully(in, new byte[(int) n]);
    }

    private static long padding(long size) {
        int rest = (int) (size % BLOCK);
        return rest == 0 ? 0 : BLOCK - rest;
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static long parseOctal(byte[] h, int off, int len) throws IOException {
        String s = cString(h, off, len).strip();
        if (s.isEmpty()) return 0;
        try {
            return Long.parseLong(s, 8);
        } catch (NumberFormatException e) {
            throw new IOException("a broken tar header: " + s);
        }
    }

    private static String cString(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) end++;
        return new String(h, off, end - off, StandardCharsets.UTF_8);
    }

    /** The {@code path} of PAX records ({@code <len> key=value\n}…, each length in bytes). */
    private static String paxPath(byte[] records) throws IOException {
        String path = null;
        int i = 0;
        while (i < records.length) {
            int space = i;
            while (space < records.length && records[space] != ' ') space++;
            int len;
            try {
                len = Integer.parseInt(new String(records, i, space - i, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                throw new IOException("a broken PAX record");
            }
            if (len <= space - i || i + len > records.length) throw new IOException("a broken PAX record");
            String record = new String(records, space + 1, i + len - space - 2, StandardCharsets.UTF_8);
            if (record.startsWith("path=")) path = record.substring("path=".length());
            i += len;
        }
        if (path == null) throw new IOException("a PAX header without a path");
        return path;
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
