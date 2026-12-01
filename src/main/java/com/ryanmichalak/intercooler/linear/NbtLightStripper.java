package com.ryanmichalak.intercooler.linear;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * Optional cold-tier rewrite that drops stored light from a chunk.
 *
 * <p>Removes {@code SkyLight} and {@code BlockLight} from every entry of the
 * root {@code sections} list and sets the root {@code isLightOn} byte to 0.
 * Minecraft treats such a chunk exactly like one from an older world: it
 * relights it on the light engine thread the next time it loads. Light is
 * recomputable, so nothing is lost, but loading a stripped chunk costs a
 * relight. Returns null when the chunk has no stored light to strip.
 */
final class NbtLightStripper {

    private NbtLightStripper() {}

    static byte[] strip(byte[] a, int off, int len) {
        try {
            Walker w = new Walker(a, off, off + len);
            byte[] out = w.root();
            return w.changed ? out : null;
        } catch (IOException | RuntimeException e) {
            return null; // malformed or unusual chunk: leave it alone
        }
    }

    private static final class Walker {
        final byte[] a; int p; final int end;
        final ByteArrayOutputStream out;
        boolean changed;

        Walker(byte[] a, int p, int end) {
            this.a = a; this.p = p; this.end = end;
            this.out = new ByteArrayOutputStream(end - p);
        }

        byte[] root() throws IOException {
            int type = u8();
            if (type != 10) throw new IOException("root is not a compound");
            out.write(type);
            int nameLen = u16();
            copy(p - 2, 2 + nameLen);
            p += nameLen;
            while (true) {
                int t = u8();
                if (t == 0) { out.write(0); break; }
                int nl = u16();
                int nameStart = p;
                p += nl;
                if (p > end) throw new IOException("truncated");
                String name = new String(a, nameStart, nl, java.nio.charset.StandardCharsets.UTF_8);
                out.write(t);
                copy(nameStart - 2, nl + 2);
                if (t == 1 && name.equals("isLightOn")) {
                    int v = u8();
                    out.write(0);
                    if (v != 0) changed = true;
                } else if (t == 9 && name.equals("sections")) {
                    sections();
                } else {
                    int s = p;
                    skip(t, 0);
                    copy(s, p - s);
                }
            }
            if (p != end) throw new IOException("trailing bytes");
            return out.toByteArray();
        }

        void sections() throws IOException {
            int et = u8();
            int count = i32();
            out.write(et);
            writeI32(count);
            if (et != 10) {
                for (int i = 0; i < count; i++) {
                    int s = p;
                    skip(et, 1);
                    copy(s, p - s);
                }
                return;
            }
            for (int i = 0; i < count; i++) {
                while (true) {
                    int t = u8();
                    if (t == 0) { out.write(0); break; }
                    int nl = u16();
                    int nameStart = p;
                    p += nl;
                    if (p > end) throw new IOException("truncated");
                    int valueStart = p;
                    skip(t, 2);
                    boolean light = t == 7 && (eq(nameStart, nl, "SkyLight") || eq(nameStart, nl, "BlockLight"));
                    if (light) {
                        changed = true;
                        continue;
                    }
                    out.write(t);
                    copy(nameStart - 2, nl + 2);
                    copy(valueStart, p - valueStart);
                }
            }
        }

        boolean eq(int off, int len, String lit) {
            if (len != lit.length()) return false;
            for (int i = 0; i < len; i++) if (a[off + i] != lit.charAt(i)) return false;
            return true;
        }

        void skip(int t, int depth) throws IOException {
            if (depth > 512) throw new IOException("too deep");
            switch (t) {
                case 1 -> p += 1;
                case 2 -> p += 2;
                case 3, 5 -> p += 4;
                case 4, 6 -> p += 8;
                case 7 -> { int n = i32(); p += n; }
                case 8 -> { int n = u16(); p += n; }
                case 9 -> {
                    int et = u8();
                    int n = i32();
                    for (int i = 0; i < n; i++) skip(et, depth + 1);
                }
                case 10 -> {
                    while (true) {
                        int tt = u8();
                        if (tt == 0) break;
                        int nl = u16();
                        p += nl;
                        skip(tt, depth + 1);
                    }
                }
                case 11 -> { int n = i32(); p += n * 4; }
                case 12 -> { int n = i32(); p += n * 8; }
                default -> throw new IOException("bad tag " + t);
            }
            if (p > end || p < 0) throw new IOException("truncated");
        }

        void copy(int from, int len) throws IOException {
            if (from < 0 || from + len > end) throw new IOException("truncated");
            out.write(a, from, len);
        }

        void writeI32(int v) {
            out.write(v >>> 24); out.write(v >>> 16); out.write(v >>> 8); out.write(v);
        }

        int u8() throws IOException {
            if (p >= end) throw new IOException("truncated");
            return a[p++] & 0xFF;
        }

        int u16() throws IOException {
            if (p + 2 > end) throw new IOException("truncated");
            int v = ((a[p] & 0xFF) << 8) | (a[p + 1] & 0xFF);
            p += 2;
            return v;
        }

        int i32() throws IOException {
            if (p + 4 > end) throw new IOException("truncated");
            int v = ((a[p] & 0xFF) << 24) | ((a[p + 1] & 0xFF) << 16) | ((a[p + 2] & 0xFF) << 8) | (a[p + 3] & 0xFF);
            p += 4;
            if (v < 0) throw new IOException("negative length");
            return v;
        }
    }
}
