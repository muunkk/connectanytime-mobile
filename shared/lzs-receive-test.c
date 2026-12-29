/* Exercise overlapping LZS matches in the patched host library. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>

static void check_run(int offset, int length, unsigned char byte)
{
    unsigned char src[1400], compressed[1600], dst[sizeof src];
    int n = offset + length + 1;

    /* One or two seed bytes, a single overlapping match, then a literal. */
    for (int i = 0; i < n - 1; i++)
        src[i] = byte + i % offset;
    src[n - 1] = 0x42;
    int len = lzs_compress(compressed, sizeof compressed, src, n);
    assert(len > 0);

    memset(dst, 0xa5, sizeof dst);
    assert(lzs_decompress(dst, n, compressed, len) == n);
    assert(!memcmp(src, dst, n) && dst[n] == 0xa5);

    /* The match fits exactly, but the final literal does not. */
    memset(dst, 0xa5, sizeof dst);
    assert(lzs_decompress(dst, n - 1, compressed, len) == -EFBIG);
    assert(!memcmp(src, dst, n - 1) && dst[n - 1] == 0xa5);

    /* One byte short of the match. Only the seed may have been written. */
    memset(dst, 0xa5, sizeof dst);
    assert(lzs_decompress(dst, n - 2, compressed, len) == -EFBIG);
    assert(!memcmp(src, dst, offset));
    for (size_t i = offset; i < sizeof dst; i++)
        assert(dst[i] == 0xa5);
}

int main(void)
{
    check_run(1, 15, 0xff);
    check_run(1, 16, 0x80);
    check_run(1, 17, 0x20);
    check_run(1, 1310, 0);
    check_run(2, 1310, 0x61);

    /* Offset one, length 16, with no preceding literal. */
    const unsigned char invalid[] = {0xc0, 0xfc, 0x60, 0x00};
    unsigned char dst[16] = {0xa5};
    assert(lzs_decompress(dst, sizeof dst, invalid, sizeof invalid) == -EINVAL);
    assert(dst[0] == 0xa5);
    puts("LZS receive matches and bounds passed");
    return 0;
}
