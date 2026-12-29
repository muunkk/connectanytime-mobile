/* Compare with the unpatched compressor, including nearest-match ties and
 * bytes written before a short destination returns -EFBIG. */
#define lzs_compress original_compress
#define lzs_decompress original_decompress
#include "original-lzs.c"
#undef lzs_compress
#undef lzs_decompress
extern int lzs_compress(unsigned char *, int, const unsigned char *, int);

static unsigned char src[8192], expected[10000], actual[10000];

static int compare(int len, int cap)
{
    memset(expected, 0xa5, sizeof expected);
    memset(actual, 0xa5, sizeof actual);
    int n = original_compress(expected, cap, src, len);
    int got = lzs_compress(actual, cap, src, len);
    if (got != n || memcmp(expected, actual, sizeof actual)) {
        fprintf(stderr, "LZS mismatch at length %d, capacity %d\n", len, cap);
        exit(1);
    }
    return n;
}

int main(void)
{
    const int lengths[] = {0, 1, 2, 3, 39, 40, 127, 128, 129, 1400,
                           2047, 2048, 2049, 4096, 8192};
    unsigned state = 42;
    for (int stride = 0; stride <= 16; stride++) {
        for (size_t i = 0; i < sizeof src; i++) {
            state = state * 1664525u + 1013904223u;
            /* A two-symbol alphabet keeps both chains crowded. */
            src[i] = stride ? (i % stride ? 0 : state >> 24) : state >> 31;
        }
        for (size_t j = 0; j < sizeof lengths / sizeof lengths[0]; j++) {
            int len = lengths[j];
            int n = compare(len, sizeof actual);
            if (n <= 0) return 1;
            compare(len, n - 1);
        }
    }
    puts("LZS matches the original compressor");
    return 0;
}
