/* Feed complete synthetic records to the real CSTP loop without draining
 * the TUN queue. A DPD reply must arrive in the same call, even at depth. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <openssl/ssl.h>

enum { PAYLOAD = 1400 };
#ifdef queue_new_packet
/* Recompile only cstp.c with its copy helper redirected. The initial
 * receive allocations still succeed, so each original must be queued. */
enum { RECORDS = 64 };
static int attempts;

int fail_copy(struct openconnect_info *v, struct pkt_q *q, void *buf, int len)
{
    assert(q == &v->incoming_queue && q->count >= v->max_qlen);
    attempts++;
    return -ENOMEM;
}
#else
enum { RECORDS = 4000 };
#endif
static int records, requests, replies, compressed;

int SSL_read(SSL *ssl, void *buf, int size)
{
    unsigned char *p = buf;
    if (records == RECORDS)
        return -1;
    assert(size >= 16384 + 8);
    memcpy(p, "STF\1\0\0\0\0", 8);
    if (records == RECORDS * 3 / 4 && !requests) {
        requests++;
        p[6] = AC_PKT_DPD_OUT;
        return 8;
    }

    unsigned char data[PAYLOAD];
    memset(data, ++records, sizeof(data));
    store_be32(data, records);
    int len = PAYLOAD;
    if (compressed) {
        p[6] = AC_PKT_COMPRESSED;
        len = lzs_compress(p + 8, size - 8, data, PAYLOAD);
        assert(len > 0);
    } else {
        p[6] = AC_PKT_DATA;
        memcpy(p + 8, data, len);
    }
    store_be16(p + 4, len);
    return len + 8;
}

int SSL_get_error(const SSL *ssl, int ret)
{
    assert(ret == -1);
    return SSL_ERROR_WANT_READ;
}

int SSL_write(SSL *ssl, const void *buf, int size)
{
    assert(size == 8 && ((const unsigned char *)buf)[6] == AC_PKT_DPD_RESP);
    replies++;
    return size;
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void run(int use_lzs)
{
    int pair[2], timeout = 1000;
    struct openconnect_info *v = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(v && !socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    v->ssl_fd = pair[0];
    monitor_fd_new(v, ssl);
    v->https_ctx = SSL_CTX_new(TLS_client_method());
    assert(v->https_ctx);
    v->https_ssl = SSL_new(v->https_ctx);
    assert(v->https_ssl);
    v->ip_info.mtu = PAYLOAD;
    v->cstp_compr = use_lzs ? COMPR_LZS : 0;
    compressed = use_lzs;
    records = requests = replies = 0;

    assert(cstp_mainloop(v, &timeout, 1) == 1);
    assert(requests == 1 && replies == 1 && v->incoming_queue.count == RECORDS);
    size_t bytes = 0;
    for (int i = 1; i <= RECORDS; i++) {
        struct pkt *pkt = dequeue_packet(&v->incoming_queue);
        assert(pkt && pkt->len == PAYLOAD && load_be32(pkt->data) == (unsigned)i);
        for (int j = 4; j < PAYLOAD; j++)
            assert(pkt->data[j] == (unsigned char)i);
        assert(pkt->alloc_len >= 2048);
        if (i <= v->max_qlen)
            assert(pkt->alloc_len >= 16384);
        bytes += pkt->alloc_len;
        free_pkt(v, pkt);
    }
    printf("CSTP %s: %d packets, %zu queued bytes\n", use_lzs ? "LZS" : "plain", RECORDS, bytes);
#ifdef queue_new_packet
    assert(attempts == RECORDS - v->max_qlen);
    attempts = 0;
#else
    assert(bytes < RECORDS * 2300);
#endif
    openconnect_vpninfo_free(v);
    close(pair[1]);
}

int main(void)
{
    run(0);
    run(1);
    return 0;
}
