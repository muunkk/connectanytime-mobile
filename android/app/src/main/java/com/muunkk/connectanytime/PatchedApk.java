package com.muunkk.connectanytime;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.zip.InflaterInputStream;

/**
 * A newer APK, read as a stream rebuilt from an older one and a patch. Java, with nothing from
 * Android, so scripts/make-patches.sh proves every patch with the same code the app runs.
 *
 * The patch is untrusted, and so is what comes out: the reader must check the result's digest.
 * Here, a patch can't yield more than the expected size, read outside the base APK, run more than
 * MAX_STEPS steps or make this allocate by its numbers. The first thing that doesn't add up
 * throws Broken.
 *
 * Format, little-endian: "CAP1", the new APK's size, and the lengths of three zlib streams,
 * which follow. The first holds the steps, three varints each: how many bytes to take from the
 * third stream (new bytes), how far to move in the base APK (zigzag), and how many bytes to copy
 * from there, times two, plus one if they're unchanged. Otherwise the second stream holds a
 * byte to add to each.
 */
final class PatchedApk extends InputStream {
    static final int HEADER = 20;
    static final int MAX_STEPS = 1 << 18;

    /** Unchecked, so the updater can't mistake it for a dropped download worth resuming. */
    static final class Broken extends RuntimeException {
        Broken(Throwable cause) { super(cause); }
    }

    /** The largest patch worth fetching for an APK of this size. It's held in memory, and it's
     *  what a patch that turns out not to work can add to the full download. */
    static long maxPatch(long size) { return Math.min(size / 8, 4L << 20); }

    private final RandomAccessFile base;
    private final long baseSize;
    private final long size;
    private final InputStream steps, changes, added;
    private final byte[] window = new byte[64 * 1024];
    private final byte[] change = new byte[8 * 1024];
    private long windowAt;
    private int windowSize;
    private long done, at, take, copy;
    private boolean unchanged;
    private int count;

    PatchedApk(File base, byte[] patch, long size) {
        try {
            if (patch.length < HEADER || patch[0] != 'C' || patch[1] != 'A' || patch[2] != 'P' || patch[3] != '1')
                throw new IOException("not a patch");
            if (number(patch, 4) != size) throw new IOException("for another size");
            long a = number(patch, 8), b = number(patch, 12), c = number(patch, 16);
            if (HEADER + a + b + c != patch.length) throw new IOException("stream lengths");
            steps = new BufferedInputStream(inflate(patch, HEADER, a));
            changes = inflate(patch, HEADER + a, b);
            added = inflate(patch, HEADER + a + b, c);
            this.size = size;
            this.base = new RandomAccessFile(base, "r");
            baseSize = this.base.length();
        } catch (IOException e) { throw new Broken(e); }
    }

    private static long number(byte[] p, int i) {
        return (p[i] & 255) | (p[i + 1] & 255) << 8 | (p[i + 2] & 255) << 16 | (p[i + 3] & 255L) << 24;
    }

    private static InputStream inflate(byte[] p, long from, long length) {
        return new InflaterInputStream(new ByteArrayInputStream(p, (int) from, (int) length));
    }

    /** At most 5 bytes, so 35 bits: sums of these can't overflow a long. */
    private long varint() throws IOException {
        long value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = steps.read();
            if (b < 0) throw new EOFException("steps");
            value |= (long) (b & 127) << shift;
            if (b < 128) return value;
        }
        throw new IOException("number too long");
    }

    private void step() throws IOException {
        if (++count > MAX_STEPS) throw new IOException("too many steps");
        take = varint();
        long move = varint();
        long run = varint();
        copy = run >>> 1;
        unchanged = (run & 1) != 0;
        if (take + copy == 0 || take + copy > size - done) throw new IOException("step size");
        at += (move >>> 1) ^ -(move & 1);
        if (at < 0 || at > baseSize - copy) throw new IOException("outside the base APK");
    }

    private static void fill(InputStream in, byte[] b, int from, int n) throws IOException {
        while (n > 0) {
            int got = in.read(b, from, n);
            if (got < 0) throw new EOFException("patch data");
            from += got;
            n -= got;
        }
    }

    /** Copies up to [n] bytes of the current run from the base APK. */
    private int copy(byte[] b, int from, int n) throws IOException {
        if (at < windowAt || at >= windowAt + windowSize) {
            windowAt = at;
            windowSize = 0;
            base.seek(at);
            windowSize = base.read(window, 0, (int) Math.min(window.length, Math.max(copy, 4096)));
            if (windowSize <= 0) throw new EOFException("base APK");
        }
        int skip = (int) (at - windowAt);
        n = Math.min(n, windowSize - skip);
        if (!unchanged) n = Math.min(n, change.length);
        System.arraycopy(window, skip, b, from, n);
        if (!unchanged) {
            fill(changes, change, 0, n);
            for (int i = 0; i < n; i++) b[from + i] += change[i];
        }
        return n;
    }

    @Override public int read(byte[] b, int from, int length) {
        if (length == 0) return 0;
        int filled = 0;
        try {
            while (filled < length && done < size) {
                if (take == 0 && copy == 0) step();
                int n;
                if (take > 0) {
                    n = (int) Math.min(take, length - filled);
                    fill(added, b, from + filled, n);
                    take -= n;
                } else {
                    n = copy(b, from + filled, (int) Math.min(copy, length - filled));
                    copy -= n;
                    at += n;
                }
                filled += n;
                done += n;
            }
        } catch (IOException e) { throw new Broken(e); }
        return filled == 0 ? -1 : filled;
    }

    @Override public int read() {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
    }

    @Override public void close() throws IOException {
        steps.close();
        changes.close();
        added.close();
        base.close();
    }
}
