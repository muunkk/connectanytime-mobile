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
enum traffic { PLAIN, LZS, ALTERNATING, BOUNDARY, SMALL, SIZES };
static enum traffic traffic;
static int records, requests, replies, cancel_fd = -1;

enum { THRESHOLD = (16384 + sizeof(struct pkt)) / 2 };

static int payload_size(int i)
{
    if (traffic == SIZES) {
        const int limit = 2048 - sizeof(struct pkt);
        const int sizes[] = {39, 40, limit - 1, limit, limit + 1};
        return sizes[i % 5];
    }
    if (traffic == SMALL)
        return 40 + i % 25;
    return traffic == BOUNDARY ? THRESHOLD + i % 3 - 1 : PAYLOAD;
}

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

    unsigned char data[THRESHOLD + 1];
    int len = payload_size(++records);
    memset(data, records, len);
    data[0] = 0x45;
    store_be32(data + 1, records);
    if (traffic == LZS || (traffic >= ALTERNATING && records % 2)) {
        p[6] = AC_PKT_COMPRESSED;
        len = lzs_compress(p + 8, size - 8, data, len);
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
    if (cancel_fd >= 0) {
        char cmd = OC_CMD_CANCEL;
        assert(write(cancel_fd, &cmd, 1) == 1);
    }
    return size;
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void cycle(struct openconnect_info *v)
{
    int timeout = 1000;
    records = requests = replies = 0;

    assert(cstp_mainloop(v, &timeout, 1) == 1);
    assert(requests == 1 && replies == 1 && v->incoming_queue.count == RECORDS);
    size_t bytes = 0;
    int eligible = 0;
    for (int i = 1; i <= RECORDS; i++) {
        struct pkt *pkt = dequeue_packet(&v->incoming_queue);
        assert(pkt && pkt->len == payload_size(i));
        assert(pkt->data[0] == 0x45 && load_be32(pkt->data + 1) == (unsigned)i);
        for (int j = 5; j < pkt->len; j++)
            assert(pkt->data[j] == (unsigned char)i);
        assert(pkt->alloc_len >= sizeof(*pkt) + pkt->len);
#ifndef queue_new_packet
        if (i > v->max_qlen && pkt->len >= 40 && sizeof(*pkt) + pkt->len < 2048)
            assert(pkt->alloc_len == sizeof(*pkt) + pkt->len);
        else
            assert(pkt->alloc_len >= 2048);
#endif
        if (i <= v->max_qlen || pkt->len >= THRESHOLD)
            assert(pkt->alloc_len >= 16384);
        else
            eligible++;
        bytes += pkt->alloc_len;
        free_pkt(v, pkt);
    }
    assert(v->cstp_pkt && v->cstp_pkt->alloc_len >= 2 * THRESHOLD);
    size_t retained = v->cstp_pkt->alloc_len;
    for (struct pkt *pkt = v->free_queue.head; pkt; pkt = pkt->next) {
        assert(pkt->alloc_len >= 2048);
        retained += pkt->alloc_len;
    }
    assert(!v->incoming_queue.count && v->free_queue.count <= 2 * v->max_qlen);
    assert(retained <= (2 * v->max_qlen + 1) * (16384 + sizeof(struct pkt)));
    static const char *names[] = {"plain", "LZS", "alternating", "boundary", "small", "sizes"};
    printf("CSTP %s: %d packets, %zu queued bytes, %zu retained after drain\n",
           names[traffic], RECORDS, bytes, retained);
#ifdef queue_new_packet
    assert(attempts == eligible);
    attempts = 0;
#else
    assert(eligible > 0);
    if (traffic != BOUNDARY && traffic != SIZES)
        assert(bytes < RECORDS * 2400);
    else
        assert(bytes < RECORDS * 14500);
#endif
}

/* Cancel from the DPD response with a full TUN. Leave the entire queue
 * to session teardown, including any reused receive buffers. */
static void cancel_backlog(struct openconnect_info *v)
{
    int tun[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, tun));
    assert(!openconnect_setup_tun_fd(v, tun[0]));
    char fill[1024] = {0};
    while (write(tun[0], fill, sizeof(fill)) > 0) {}
    while (write(tun[0], fill, 1) > 0) {}
    assert(errno == EAGAIN || errno == ENOBUFS || errno == EWOULDBLOCK);
    cancel_fd = openconnect_setup_cmd_pipe(v);
    assert(cancel_fd >= 0);
    const struct vpn_proto *original = v->proto;
    struct vpn_proto proto = *original;
    proto.vpn_close_session = NULL;
    v->proto = &proto;
    records = requests = replies = 0;
    assert(openconnect_mainloop(v, 0, 0) == -EINTR);
    assert(replies == 1 && v->incoming_queue.count == RECORDS);
    v->proto = original;
    cancel_fd = -1;
    close(tun[0]);
    close(tun[1]);
}

static void run(enum traffic mode)
{
    int pair[2];
    struct openconnect_info *v = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(v && !socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    v->ssl_fd = pair[0];
    monitor_fd_new(v, ssl);
    v->https_ctx = SSL_CTX_new(TLS_client_method());
    assert(v->https_ctx);
    v->https_ssl = SSL_new(v->https_ctx);
    assert(v->https_ssl);
    v->ip_info.mtu = PAYLOAD;
    v->cstp_compr = mode == PLAIN ? 0 : COMPR_LZS;
    traffic = mode;
    for (int i = 0; i < 3; i++)
        cycle(v);
    if (mode == ALTERNATING)
        cancel_backlog(v);
    openconnect_vpninfo_free(v);
    close(pair[1]);
}

int main(void)
{
    alarm(20);
    run(SIZES);
    run(SMALL);
    run(PLAIN);
    run(LZS);
    run(BOUNDARY);
    run(ALTERNATING);
    return 0;
}
