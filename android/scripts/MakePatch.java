package com.muunkk.connectanytime;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Makes the update patches for a release; run it with make-patches.sh. Each one is applied with
 * the app's own PatchedApk and compared with the new APK before it gets its final name.
 */
final class MakePatch {
    private static final Pattern NAME = Pattern.compile("(ConnectAnytime-\\d+(?:\\.\\d+){1,3}-(\\d{1,9}))\\.apk");
    /** The shortest match worth a step, and the bits of its hash. */
    private static final int MATCH = 12, BITS = 22;
    /** A stretch of this many equal bytes is copied unchanged, with nothing to add. */
    private static final int EQUAL = 1024;

    public static void main(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("usage: make-patches.sh NEW.apk OLD.apk...");
        Path next = Path.of(args[0]);
        Matcher to = name(next);
        for (String arg : Arrays.asList(args).subList(1, args.length)) {
            Path old = Path.of(arg);
            Matcher from = name(old);
            if (Integer.parseInt(from.group(2)) >= Integer.parseInt(to.group(2)))
                throw new IllegalArgumentException(old + " isn't older than " + next);
            byte[] base = Files.readAllBytes(old), target = Files.readAllBytes(next);
            StringBuilder digest = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(base)) digest.append(String.format("%02x", b));
            // The name ReleaseFeed.patches looks for.
            Path out = next.resolveSibling(to.group(1) + "-from-" + from.group(2) + "-" + digest.substring(0, 16) + ".patch");
            Files.deleteIfExists(out);
            Path unproven = out.resolveSibling(out.getFileName() + ".unproven");
            try {
                Files.write(unproven, new MakePatch(base, target).patch());
                long size = Files.size(unproven);
                if (size > PatchedApk.maxPatch(target.length)) {
                    System.out.printf("SKIPPED: %s: %,d bytes is too large to be worth it; that version downloads the whole APK%n", out.getFileName(), size);
                    continue;
                }
                prove(old, unproven, next);
                Files.move(unproven, out);
                System.out.printf("PASS: %s rebuilds %s exactly: %,d bytes instead of %,d (%.1fx)%n",
                    out.getFileName(), next.getFileName(), size, target.length, (double) target.length / size);
            } finally { Files.deleteIfExists(unproven); }
        }
    }

    private static Matcher name(Path apk) {
        Matcher m = NAME.matcher(apk.getFileName().toString());
        if (!m.matches()) throw new IllegalArgumentException(apk + " isn't named ConnectAnytime-<versionName>-<versionCode>.apk");
        return m;
    }

    private static void prove(Path old, Path patch, Path next) throws IOException {
        try (InputStream rebuilt = new PatchedApk(old.toFile(), Files.readAllBytes(patch), Files.size(next));
             InputStream expected = new BufferedInputStream(Files.newInputStream(next))) {
            byte[] a = new byte[64 * 1024], b = new byte[a.length];
            while (true) {
                int n = rebuilt.readNBytes(a, 0, a.length), m = expected.readNBytes(b, 0, b.length);
                if (n != m || !Arrays.equals(a, b)) throw new IOException(patch + " doesn't rebuild " + next);
                if (n == 0) return;
            }
        }
    }

    private final byte[] base, target;
    private final ByteBuffer baseWords, targetWords;
    private final ByteArrayOutputStream steps = new ByteArrayOutputStream(), changes = new ByteArrayOutputStream(), added = new ByteArrayOutputStream();

    private MakePatch(byte[] base, byte[] target) {
        this.base = base;
        this.target = target;
        baseWords = ByteBuffer.wrap(base).order(ByteOrder.LITTLE_ENDIAN);
        targetWords = ByteBuffer.wrap(target).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int hash(ByteBuffer b, int i) {
        return (int) (((b.getLong(i) * 0x9E3779B97F4A7C15L) ^ (b.getInt(i + 8) * 0xC2B2AE3D27D4EB4FL)) >>> (64 - BITS));
    }

    /** How many bytes from [t] in the target and [b] in the base are the same. */
    private int equal(int t, int b) {
        int n = Arrays.mismatch(target, t, target.length, base, b, base.length);
        return n < 0 ? target.length - t : n;
    }

    /**
     * As in bsdiff: finds long matches, then stretches each over the few bytes that differ
     * (moved addresses in code), which are sent as differences that compress well.
     */
    private byte[] patch() throws IOException {
        int[] head = new int[1 << BITS], next = new int[base.length];
        Arrays.fill(head, -1);
        for (int i = base.length - MATCH; i >= 0; i--) {
            int h = hash(baseWords, i);
            next[i] = head[h];
            head[h] = i;
        }
        int at = 0, taken = 0, copied = 0; // target position; end of the last copy in the target and in the base
        while (at < target.length) {
            int found = -1, length = 0;
            // Carry on beside the last copy if that works.
            long beside = (long) at - taken + copied;
            if (beside < base.length) {
                int n = equal(at, (int) beside);
                if (n >= 8) { found = (int) beside; length = n; }
            }
            if (length < 64 && at + MATCH <= target.length) {
                int margin = found < 0 ? 0 : 16;
                int tries = 400;
                for (int i = head[hash(targetWords, at)]; i >= 0 && tries > 0 && length < 1 << 16; i = next[i], tries--) {
                    int n = equal(at, i);
                    if (n >= MATCH && n > length + margin) { found = i; length = n; }
                }
            }
            if (found < 0) { at++; continue; }
            int back = 0, forward = length;
            for (int i = 1, same = 0, best = 0; i <= Math.min(at - taken, found) && i - back <= 64; i++) {
                if (target[at - i] == base[found - i]) same++;
                if (2 * same - i > best) { best = 2 * same - i; back = i; }
            }
            int limit = Math.min(target.length - at, base.length - found);
            for (int i = length + 1, same = length, best = length; i <= limit && i - forward <= 64; i++) {
                if (target[at + i - 1] == base[found + i - 1]) same++;
                if (2 * same - i >= best) { best = 2 * same - i; forward = i; }
            }
            copy(taken, at - back, found - back, back + forward, found - back - copied);
            taken = at = at + forward;
            copied = found + forward;
        }
        if (taken < target.length) {
            added.write(target, taken, target.length - taken);
            step(target.length - taken, 0, 0);
        }
        byte[][] streams = { deflate(steps), deflate(changes), deflate(added) };
        ByteArrayOutputStream patch = new ByteArrayOutputStream();
        ByteBuffer header = ByteBuffer.allocate(PatchedApk.HEADER).order(ByteOrder.LITTLE_ENDIAN).put(new byte[] { 'C', 'A', 'P', '1' }).putInt(target.length);
        for (byte[] s : streams) header.putInt(s.length);
        patch.write(header.array());
        for (byte[] s : streams) patch.write(s);
        return patch.toByteArray();
    }

    /** New bytes from [from] to [t], then a copy, split so that long equal stretches add nothing. */
    private void copy(int from, int t, int b, int length, long move) {
        int take = t - from;
        added.write(target, from, take);
        for (int i = 0; i < length;) {
            int end = i + Math.min(equal(t + i, b + i), length - i);
            boolean unchanged = end - i >= EQUAL || (i == 0 && end == length);
            if (!unchanged) {
                while (end < length) {
                    int n = Math.min(equal(t + end, b + end), length - end);
                    if (n >= EQUAL) break;
                    end = Math.min(end + n + 1, length);
                }
                for (int k = i; k < end; k++) changes.write(target[t + k] - base[b + k]);
            }
            step(take, move, (long) (end - i) << 1 | (unchanged ? 1 : 0));
            take = 0;
            move = 0;
            i = end;
        }
    }

    private void step(long take, long move, long run) {
        varint(take);
        varint(move << 1 ^ move >> 63);
        varint(run);
    }

    private void varint(long v) {
        for (; v > 127; v >>>= 7) steps.write((int) (v & 127 | 128));
        steps.write((int) v);
    }

    private static byte[] deflate(ByteArrayOutputStream bytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Deflater best = new Deflater(Deflater.BEST_COMPRESSION);
        try (DeflaterOutputStream d = new DeflaterOutputStream(out, best)) { bytes.writeTo(d); }
        best.end();
        return out.toByteArray();
    }
}
