/* Compare the patched library with the release tarball, including all bytes
 * written before -EFBIG and the untouched tail of the destination. */
#define lzs_compress original_compress
#define lzs_decompress original_decompress
#include "original-lzs.c"
#undef lzs_compress
#undef lzs_decompress
extern int lzs_compress(unsigned char *, int, const unsigned char *, int);

static unsigned char src[1501];

static void compare(int len, int cap, int dst)
{
    unsigned char expected[sizeof src + 2048], actual[sizeof expected];
    memset(expected, 0xa5, sizeof expected);
    memcpy(expected, src, len);
    memcpy(actual, expected, sizeof actual);
    int n = original_compress(expected + dst, cap, expected, len);
    int got = lzs_compress(actual + dst, cap, actual, len);
    if (got != n || memcmp(expected, actual, sizeof actual)) {
        fprintf(stderr, "LZS mismatch at length %d, capacity %d, offset %d\n", len, cap, dst);
        exit(1);
    }
}

int main(void)
{
    unsigned state = 42;
    for (int pattern = 0; pattern < 3; pattern++) {
        for (size_t i = 0; i < sizeof src; i++) {
            state = state * 1664525u + 1013904223u;
            if (pattern == 0)
                src[i] = state >> 24;
            else if (pattern == 1)
                src[i] = 0;
            else
                /* Many 00 pairs followed by different bytes. */
                src[i] = i % 3 ? 0 : i / 3;
        }
        for (int len = 0; len <= 129; len++)
            for (int cap = 0; cap <= len * 9 / 8 + 2; cap++)
                compare(len, cap, sizeof src);
        for (int len = 1499; len <= 1501; len++) {
            compare(len, 2048, sizeof src);
            compare(len, len, sizeof src);
            compare(len, 1, sizeof src);
        }
        /* Output overwrites pairs the compressor has yet to read. */
        compare(52, 52, 2);
    }
    puts("Short LZS packets match the original compressor");
    return 0;
}
