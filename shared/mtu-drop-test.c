/* DTLS can detect a smaller MTU than the tunnel interface was given, and the interface
 * keeps handing over larger packets. Run OpenConnect's own TUN, DTLS and CSTP loops and
 * check that each packet still leaves once and whole: over TLS, in order, if it is too
 * big for DTLS, and otherwise over DTLS without waiting for the big ones. Only a full
 * queue for TLS may lose packets, the oldest big ones. A TLS connection that is slow to
 * take them isn't dead. Only the TLS and DTLS record calls are replaced. No network. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <malloc/malloc.h>
#include <pthread.h>
#include <openssl/ssl.h>

enum { NEGOTIATED = 1294, DETECTED = 577, MAX_SENT = 2048 };
#ifndef TLS_QUEUE_MAX /* without the patch */
enum { TLS_QUEUE_MAX = 1024 };
#endif
enum fault { NONE, TLS_BLOCKED, TLS_STUCK, TLS_SLOW, DTLS_BLOCKED, DTLS_DEAD };

static struct openconnect_info *vpn;
static struct vpn_proto proto;
static int tun[2], tls[2], cmd, passes, failures, ssl_error, shortest_wait;
static enum fault fault;
static _Atomic int blocked;
static struct { int dtls, len, seq, whole; double at; } sent[MAX_SENT];
static int nsent, expected;

static double ms(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void command(char c)
{
    assert(write(cmd, &c, 1) == 1);
}

int SSL_read(SSL *ssl, void *buf, int size)
{
    ssl_error = SSL_ERROR_WANT_READ;
    return -1;
}

int SSL_get_error(const SSL *ssl, int ret)
{
    return ssl_error;
}

int SSL_write(SSL *ssl, const void *buf, int size)
{
    const unsigned char *p = buf;
    int dtls = ssl == vpn->dtls_ssl, head = dtls ? 1 : 8;

    if (dtls && nsent && (fault == DTLS_BLOCKED || fault == DTLS_DEAD)) {
        ssl_error = fault == DTLS_DEAD ? SSL_ERROR_SSL : SSL_ERROR_WANT_WRITE;
        return -1;
    }
    if (!dtls && blocked) {
        ssl_error = SSL_ERROR_WANT_WRITE;
        return -1;
    }
    if (size <= 8)
        return size; /* a DPD request */
    if (!dtls && fault == TLS_SLOW) { /* has room only every other time */
        static int full;
        full = !full;
        ssl_error = SSL_ERROR_WANT_WRITE;
        if (full)
            return -1;
        usleep(45000);
    }
    assert(nsent < MAX_SENT && size > head + 20);
    assert(dtls ? p[0] == AC_PKT_DATA : p[6] == AC_PKT_DATA && load_be16(p + 4) == size - 8);
    p += head;
    size -= head;
    int whole = load_be16(p + 2) == size;
    for (int i = 6; i < size; i++)
        whole = whole && p[i] == (unsigned char)(p[5] + i);
    sent[nsent].dtls = dtls;
    sent[nsent].len = size;
    sent[nsent].seq = load_be16(p + 4);
    sent[nsent].at = ms();
    sent[nsent++].whole = whole;
    if (nsent == expected)
        command(OC_CMD_CANCEL);
    return size + head;
}

static int count_tcp(struct openconnect_info *v, int *timeout, int readable)
{
    int before = *timeout;
    passes++;
    int work = cstp_mainloop(v, timeout, readable);
    if (*timeout < before && *timeout < shortest_wait)
        shortest_wait = *timeout;
    return work;
}

/* What the server sends in its CONNECT reply. */
static void negotiate(int mtu)
{
    struct oc_vpn_option *opts = NULL;
    struct oc_ip_info ip = { .mtu = mtu };
    ip.addr = add_option_dup(&opts, "X-CSTP-Address", "192.0.2.1", -1);
    ip.netmask = add_option_dup(&opts, "X-CSTP-Netmask", "255.255.255.0", -1);
    assert(!install_vpn_opts(vpn, opts, &ip));
}

static SSL *new_ssl(void)
{
    SSL_CTX *ctx = SSL_CTX_new(TLS_client_method());
    SSL *ssl = SSL_new(ctx);
    assert(ssl);
    SSL_CTX_free(ctx);
    return ssl;
}

static void start(int mtu)
{
    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    proto = *vpn->proto;
    proto.tcp_mainloop = count_tcp;
    proto.vpn_close_session = NULL;
    vpn->proto = &proto;
    negotiate(mtu);
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, tun));
    int size = 1 << 21;
    for (int i = 0; i < 2; i++) {
        assert(!setsockopt(tun[i], SOL_SOCKET, SO_SNDBUF, &size, sizeof size));
        assert(!setsockopt(tun[i], SOL_SOCKET, SO_RCVBUF, &size, sizeof size));
    }
    assert(!openconnect_setup_tun_fd(vpn, tun[0]));

    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, tls));
    assert(!set_sock_nonblock(tls[0]));
    vpn->https_ssl = new_ssl();
    vpn->ssl_fd = tls[0];
    monitor_fd_new(vpn, ssl);
    monitor_read_fd(vpn, ssl);

    vpn->dtls_fd = socket(AF_INET, SOCK_DGRAM, 0);
    assert(vpn->dtls_fd >= 0);
    vpn->dtls_ssl = new_ssl();
    monitor_fd_new(vpn, dtls);
    monitor_read_fd(vpn, dtls);
    vpn->dtls_state = DTLS_ESTABLISHED;

    cmd = openconnect_setup_cmd_pipe(vpn);
    assert(cmd >= 0);
    nsent = passes = blocked = 0;
    shortest_wait = INT_MAX;
    fault = NONE;
}

static void stop(void)
{
    openconnect_vpninfo_free(vpn); /* closes the TLS and DTLS sockets */
    close(tun[0]);
    close(tun[1]);
    close(tls[1]);
}

static void packets(const int *len, int count)
{
    unsigned char p[4 + 2048] = { 0, 0, 0, AF_INET }; /* utun's address family */
    expected = count;
    for (int i = 0; i < count; i++) {
        p[4] = 0x45;
        p[5] = 0;
        store_be16(p + 6, len[i]);
        store_be16(p + 8, i);
        for (int j = 6; j < len[i]; j++)
            p[4 + j] = i + j;
        assert(write(tun[1], p, len[i] + 4) == len[i] + 4);
    }
}

/* way has a D or a T for each packet: over DTLS or TLS */
static void check(const char *name, const int *len, int count, const char *way)
{
    int ok = nsent == count && passes < 50, seen[2] = { -1, -1 }, tls_began = 0;
    for (int i = 0; i < nsent && ok; i++) {
        int seq = sent[i].seq, dtls = sent[i].dtls;
        ok = sent[i].whole && seq < count && seq > seen[dtls] && sent[i].len == len[seq] &&
             way[seq] == (dtls ? 'D' : 'T');
        seen[dtls] = seq;
        /* While TLS is blocked, the small packets must not wait for it. */
        tls_began |= !dtls;
        ok = ok && !(fault == TLS_BLOCKED && dtls && tls_began);
    }
    printf("%s: %d/%d sent, %d passes: %s\n", name, nsent, count, passes, ok ? "ok" : "FAILED");
    if (ok)
        return;
    failures++;
    for (int i = 0; i < nsent; i++)
        printf("    packet %d, %d bytes%s over %s\n", sent[i].seq, sent[i].len,
               sent[i].whole ? "" : " (cut or damaged)", sent[i].dtls ? "DTLS" : "TLS");
}

/* Make the TLS socket really unwritable, so that a loop which doesn't sleep shows up. */
static void block_tls(void)
{
    char filler[4096] = { 0 };
    while (write(tls[0], filler, sizeof filler) > 0) {}
    assert(errno == EAGAIN);
    blocked = 1;
}

static void *unblock(void *unused)
{
    char buf[4096];
    usleep(200000);
    if (fault == TLS_STUCK) {
        command(OC_CMD_CANCEL);
        return NULL;
    }
    blocked = 0;
    while (recv(tls[1], buf, sizeof buf, MSG_DONTWAIT) > 0) {}
    return NULL;
}

static void run(const char *name, enum fault which, int mtu, const int *len, int count, const char *way)
{
    pthread_t thread;
    int waits = which == TLS_BLOCKED || which == TLS_STUCK;
    fault = which;
    vpn->ip_info.mtu = mtu; /* as dtls_detect_mtu() does */
    packets(len, count);
    if (waits) {
        block_tls();
        assert(!pthread_create(&thread, NULL, unblock, NULL));
    }
    assert(openconnect_mainloop(vpn, 0, 0) == -EINTR);
    if (waits)
        assert(!pthread_join(thread, NULL));
    if (name)
        check(name, len, count, way);
}

/* More big packets than may wait for a stalled TLS, then small ones. */
enum { BIG = TLS_QUEUE_MAX + 100, SMALL = 10, STALL_MS = 500 };

static void *stall(void *unused)
{
    char buf[4096];
    usleep(STALL_MS * 1000);
    blocked = 0;
    while (recv(tls[1], buf, sizeof buf, MSG_DONTWAIT) > 0) {}
    usleep(300000);
    command(OC_CMD_CANCEL);
    return NULL;
}

static void full_queue(const char *name, int dtls_state)
{
    int len[BIG + SMALL], got[BIG + SMALL] = { 0 }, big = 0, small = 0, bad = 0, last = -1;
    int dtls = dtls_state == DTLS_ESTABLISHED;
    double small_wait = 0;
    pthread_t thread;
    for (int i = 0; i < BIG + SMALL; i++)
        len[i] = i < BIG ? NEGOTIATED : 100;
    start(NEGOTIATED);
    fault = TLS_STUCK;
    vpn->ip_info.mtu = DETECTED;
    vpn->dtls_state = dtls_state;
    packets(len, BIG + SMALL);
    expected = -1;
    block_tls();
    double began = ms();
    assert(!pthread_create(&thread, NULL, stall, NULL));
    assert(openconnect_mainloop(vpn, 0, 0) == -EINTR);
    assert(!pthread_join(thread, NULL));
    for (int i = 0; i < nsent; i++) {
        int seq = sent[i].seq;
        bad += !sent[i].whole || seq >= BIG + SMALL || got[seq]++ || sent[i].len != len[seq];
        if (seq < BIG) {
            bad += sent[i].dtls || seq < last;
            last = seq;
            big++;
        } else {
            small++;
            small_wait = MAX(small_wait, sent[i].at - began);
        }
    }
    /* Packet 0 must stay: TLS may have sent part of it. Then the newest that fit. */
    int ok = !bad && got[0] && got[BIG - 1] && small == SMALL && passes < 200 && shortest_wait > 1000;
    ok = ok && (dtls ? big == TLS_QUEUE_MAX + 1 && small_wait < STALL_MS / 2 : big == BIG);
    printf("%s: %d/%d big, %d/%d small within %.0f ms, %d passes: %s\n", name, big, BIG, small, SMALL,
           small_wait, passes, ok ? "ok" : "FAILED");
    failures += !ok;
    stop();
}

/* Nothing arrives over TLS, as when the server answers over DTLS. That must only count
 * against it while it takes no data either. */
static int given_up;

static int watch_tcp(struct openconnect_info *v, int *timeout, int readable)
{
    if (time(NULL) + 1 >= v->ssl_times.last_rx + 2 * v->ssl_times.dpd) {
        given_up = 1; /* cstp_mainloop() would soon reconnect */
        command(OC_CMD_CANCEL);
        v->ssl_times.last_rx = time(NULL);
    }
    return cstp_mainloop(v, timeout, readable);
}

static void quiet_tls(const char *name, enum fault which)
{
    int len[100];
    for (int i = 0; i < 100; i++)
        len[i] = NEGOTIATED;
    start(NEGOTIATED);
    proto.tcp_mainloop = watch_tcp;
    vpn->ip_info.mtu = DETECTED;
    vpn->ssl_times.dpd = 2;
    vpn->ssl_times.last_rx = time(NULL);
    given_up = 0;
    packets(len, 100);
    fault = which;
    if (which == TLS_STUCK)
        block_tls();
    int ended = openconnect_mainloop(vpn, 0, 0) == -EINTR;
    int ok = ended && (which == TLS_SLOW ? !given_up && nsent == 100 : given_up && !nsent);
    printf("%s: %d/100 sent, %s: %s\n", name, nsent, given_up ? "given up" : "kept", ok ? "ok" : "FAILED");
    failures += !ok;
    stop();
}

static int blocks_in_use(void)
{
    malloc_statistics_t s;
    malloc_zone_statistics(NULL, &s);
    return s.blocks_in_use;
}

#define RUN(name, fault, mtu, way, ...) do { \
        static const int len[] = { __VA_ARGS__ }; \
        run(name, fault, mtu, len, sizeof len / sizeof *len, way); \
    } while (0)

int main(void)
{
    alarm(30);
    setvbuf(stdout, NULL, _IONBF, 0);

    start(NEGOTIATED);
    RUN("no drop, all over DTLS", NONE, NEGOTIATED, "DDDDD", 100, 1294, 60, 1294, 577);
    stop();

    start(NEGOTIATED);
    RUN("small packets after a drop, all over DTLS", NONE, DETECTED, "DDDD", 100, 577, 60, 576);
    stop();

    start(NEGOTIATED);
    RUN("only the large ones go over TLS", NONE, DETECTED, "DDTDTTD", 100, 577, 578, 60, 1294, 1294, 200);
    stop();

    start(NEGOTIATED);
    RUN("TLS blocked for a while", TLS_BLOCKED, DETECTED, "DTDTDT", 100, 1294, 60, 1294, 200, 1294);
    stop();

    start(NEGOTIATED);
    RUN("DTLS would block", DTLS_BLOCKED, DETECTED, "DTTTTT", 100, 1294, 60, 1294, 200, 1000);
    stop();

    start(NEGOTIATED);
    RUN("DTLS fails", DTLS_DEAD, DETECTED, "DTTTTT", 100, 1294, 60, 1294, 200, 1000);
    stop();

    full_queue("TLS stalls with its queue full", DTLS_ESTABLISHED);
    full_queue("TLS stalls without DTLS", DTLS_DISABLED);

    quiet_tls("TLS is slow but takes data", TLS_SLOW);
    quiet_tls("TLS takes nothing", TLS_STUCK);

    /* iOS changes the MTU of the same interface after a reconnect. */
    start(1200);
    negotiate(1400);
    RUN("interface grew after a reconnect", NONE, DETECTED, "DTDT", 100, 1400, 60, 1400);
    stop();

    /* Until it does, or Android has switched, the old size keeps coming. */
    start(1400);
    negotiate(1200);
    RUN("reconnect got a smaller MTU", NONE, 1200, "DTDT", 1200, 1400, 60, 1201);
    stop();

    /* A rejoin is a new session on an interface made for the last one. */
    start(1200);
    RUN("interface from an earlier session", NONE, 1200, "DTDT", 1200, 1400, 60, 1500);
    stop();

    /* Stopping while TLS holds a packet must free it. */
    int before = 0, sessions = 40, held = 0;
    for (int i = -5; i < sessions; i++) {
        if (!i)
            before = blocks_in_use();
        start(NEGOTIATED);
        RUN(NULL, TLS_STUCK, DETECTED, "", 1294, 1294, 1294);
        held += i >= 0 && vpn->current_ssl_pkt && !nsent && passes < 50;
        stop();
    }
    int left = blocks_in_use() - before;
    int ok = held == sessions && left < sessions / 2;
    printf("stopped %d times, %d while TLS held a packet: %d blocks left: %s\n", sessions, held, left,
           ok ? "ok" : "FAILED");
    failures += !ok;
    return failures > 0;
}
