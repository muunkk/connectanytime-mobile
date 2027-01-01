/* Local only. Exercise the library's AnyConnect DTLS, TUN and command loops.
 * Substitute the record boundary so SSL can have data without fd readiness. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <pthread.h>
#include <openssl/ssl.h>

enum scenario { NORMAL, BLOCKED, BUFFERED, READABLE, SWITCH, PAUSE, DISCONNECT, DROPPED, REFUSED };
static enum scenario scenario;
static int tun[2], replacement[2], udp, cmd;
static pthread_t thread;
static void *peer(void *unused);
static int passes, records, keepalives, sent, switches;
static struct openconnect_info *vpn;

int SSL_read(SSL *ssl, void *buf, int size)
{
    unsigned char *p = buf;
    assert(ssl == vpn->dtls_ssl && size >= 25);
    assert(read_fd_monitored(vpn, dtls));
    if (records == 2 && (scenario == READABLE || scenario == DROPPED)) {
        char byte;
        assert(recv(udp, &byte, 1, MSG_DONTWAIT) == 1);
        if (byte == 'd') /* SSL discarded a datagram, wait for the next */
            return -1;
    }
    if (records == 3)
        return -1;
    memset(p, 0, 25);
    p[0] = AC_PKT_DATA;
    p[1] = 0x45;
    p[24] = ++records;
    return 25;
}

int SSL_get_error(const SSL *ssl, int ret)
{
    assert(ssl == vpn->dtls_ssl && ret == -1);
    return SSL_ERROR_WANT_READ;
}

int SSL_write(SSL *ssl, const void *buf, int size)
{
    const unsigned char *p = buf;
    assert(ssl == vpn->dtls_ssl);
    if (p[0] == AC_PKT_KEEPALIVE)
        keepalives++;
    else {
        assert(p[0] == AC_PKT_DATA && p[size - 1] == 42);
        /* Start the peer only after the outbound path has run. Otherwise
         * a fast reader can cancel the normal case in the first turn. */
        assert(!sent);
        sent++;
        assert(!pthread_create(&thread, NULL, peer, NULL));
    }
    return size;
}

static int tcp(struct openconnect_info *v, int *timeout, int readable)
{
    passes++;
    assert(v->incoming_queue.count <= v->max_qlen);
    if (scenario == DISCONNECT && passes == 2) {
        v->quit_reason = "Server request";
        return -EPIPE;
    }
    return 0;
}

static void swap(void *ctx, const struct oc_stats *stats)
{
    assert(!read_fd_monitored(vpn, dtls));
    assert(!openconnect_setup_tun_fd(vpn, replacement[0]));
    switches++;
}

static void command(char c)
{
    assert(write(cmd, &c, 1) == 1);
}

static void *peer(void *unused)
{
    if (scenario == DISCONNECT)
        return NULL;
    if (scenario != NORMAL)
        usleep(100000);
    if (scenario == SWITCH)
        command(OC_CMD_STATS);
    if (scenario != BLOCKED && scenario != REFUSED && scenario != PAUSE) {
        int fd = scenario == SWITCH ? replacement[1] : tun[1];
        for (int i = 1; i <= 3;) {
            unsigned char b[1500];
            ssize_t n = read(fd, b, sizeof(b));
            assert(n > 0);
            if (n == 1 || n == 1400) /* filler */
                continue;
            assert(n >= 24 && b[n - 24] == 0x45 && b[n - 1] == i);
            if (scenario == DROPPED && i == 2) {
                struct sockaddr_in addr;
                socklen_t len = sizeof(addr);
                assert(!getsockname(udp, (struct sockaddr *)&addr, &len));
                assert(sendto(udp, "x", 1, 0, (struct sockaddr *)&addr, len) == 1);
            }
            i++;
        }
    }
    command(scenario == PAUSE ? OC_CMD_PAUSE : OC_CMD_CANCEL);
    return NULL;
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void start_dtls(void)
{
    udp = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in addr = { .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
    socklen_t len = sizeof(addr);
    assert(!bind(udp, (struct sockaddr *)&addr, len));
    assert(!getsockname(udp, (struct sockaddr *)&addr, &len));
    if (scenario == READABLE || scenario == BLOCKED)
        assert(sendto(udp, "x", 1, 0, (struct sockaddr *)&addr, len) == 1);
    if (scenario == DROPPED)
        assert(sendto(udp, "d", 1, 0, (struct sockaddr *)&addr, len) == 1);
    if (scenario == REFUSED) {
        /* Connect to a closed loopback port. The first two buffered records
         * fill the queue before the library can consume the refusal. */
        int peer_fd = socket(AF_INET, SOCK_DGRAM, 0);
        addr.sin_port = 0;
        assert(!bind(peer_fd, (struct sockaddr *)&addr, len));
        assert(!getsockname(peer_fd, (struct sockaddr *)&addr, &len));
        close(peer_fd);
        assert(!connect(udp, (struct sockaddr *)&addr, len));
        assert(send(udp, "x", 1, 0) == 1);
    }
    vpn->dtls_fd = udp;
    monitor_fd_new(vpn, dtls);
    monitor_read_fd(vpn, dtls);
    monitor_except_fd(vpn, dtls);
    SSL_CTX *ctx = SSL_CTX_new(DTLS_client_method());
    assert(ctx && (vpn->dtls_ssl = SSL_new(ctx)));
    SSL_CTX_free(ctx);
    vpn->dtls_state = DTLS_ESTABLISHED;
}

static void run(enum scenario which, int type)
{
    scenario = which;
    passes = records = keepalives = sent = switches = 0;
    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    struct vpn_proto proto = *vpn->proto;
    proto.tcp_mainloop = tcp;
    proto.vpn_close_session = NULL;
    vpn->proto = &proto;
    if (which != NORMAL)
        vpn->max_qlen = 2;
    vpn->ip_info.mtu = 1400;
    assert(!socketpair(AF_UNIX, type, 0, tun));
    assert(!openconnect_setup_tun_fd(vpn, tun[0]));
    if (which == SWITCH) {
        assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, replacement));
        openconnect_set_stats_handler(vpn, swap);
    }
    if (which != NORMAL) {
        char filler[1400] = {0};
        while (write(tun[0], filler, sizeof(filler)) > 0) {}
        while (write(tun[0], filler, 1) > 0) {}
        assert(errno == ENOBUFS || errno == EAGAIN || errno == EWOULDBLOCK);
    }

    start_dtls();
    vpn->dtls_times.keepalive = 60; /* due immediately */
    unsigned char outgoing[28] = {0};
    outgoing[27] = 42;
    assert(write(tun[1], outgoing, sizeof(outgoing)) == sizeof(outgoing));
    cmd = openconnect_setup_cmd_pipe(vpn);
    assert(cmd >= 0);

    clock_t start = clock();
    int ret = openconnect_mainloop(vpn, 0, 0);
    assert(sent == 1 && !pthread_join(thread, NULL));
    static const char *names[] = {"normal", "blocked", "buffered", "readable", "switch", "pause", "disconnect", "dropped", "refused"};
    printf("DTLS %s (%s): %d passes, %.3f ms CPU\n", names[which],
           type == SOCK_STREAM ? "stream" : "datagram", passes,
           (clock() - start) * 1000.0 / CLOCKS_PER_SEC);
    assert(ret == (which == PAUSE ? 0 : which == DISCONNECT ? -EPIPE : -EINTR));
    assert(passes < 100 && keepalives == 1);
    assert(switches == (which == SWITCH));
    if (which == PAUSE)
        assert(vpn->dtls_fd == -1 && vpn->dtls_state == DTLS_SLEEPING);
#ifdef HAVE_EPOLL
    if (which == REFUSED) {
        int error;
        socklen_t len = sizeof(error);
        assert(vpn->epoll_fd >= 0);
        assert(!getsockopt(udp, SOL_SOCKET, SO_ERROR, &error, &len));
        assert(error == ECONNREFUSED);
    }
#endif
    if (which == BLOCKED || which == REFUSED || which == PAUSE || which == DISCONNECT)
        assert(records == 2 && vpn->incoming_queue.count == 2);
    else
        assert(records == 3 && !vpn->incoming_queue.count && read_fd_monitored(vpn, dtls));
    if (which == PAUSE) {
        /* Re-enter on the same session, as both bridges do. Supply a
         * fresh established transport in place of a live handshake. */
        scenario = BUFFERED;
        start_dtls();
        assert(!pthread_create(&thread, NULL, peer, NULL));
        assert(openconnect_mainloop(vpn, 0, 0) == -EINTR);
        assert(!pthread_join(thread, NULL));
        assert(records == 3 && !vpn->incoming_queue.count && passes < 100);
    }
    openconnect_vpninfo_free(vpn);
    close(tun[0]);
    close(tun[1]);
    if (which == SWITCH) {
        close(replacement[0]);
        close(replacement[1]);
    }
}

/* A backlog such as a burst of CSTP traffic shares this TUN write path.
 * The reader must not pay another full stall timeout every few packets. */
enum { BURST = 1600, PAYLOAD = 1400 };

static void *drain(void *unused)
{
    usleep(100000);
    struct timespec start, end;
    assert(!clock_gettime(CLOCK_MONOTONIC, &start));
    for (int i = 0; i < BURST;) {
        unsigned char buf[PAYLOAD + 4];
        ssize_t len = read(tun[1], buf, sizeof(buf));
        if (len == 1) /* filler */
            continue;
        assert(len == PAYLOAD || len == PAYLOAD + 4);
        int seq;
        memcpy(&seq, buf + len - sizeof(seq), sizeof(seq));
        assert(seq == i);
        i++;
    }
    assert(!clock_gettime(CLOCK_MONOTONIC, &end));
    double elapsed_ms = (end.tv_sec - start.tv_sec) * 1000.0 +
                        (end.tv_nsec - start.tv_nsec) / 1e6;
    command(OC_CMD_CANCEL);
    printf("TUN drained %d packets in %.1f ms\n", BURST, elapsed_ms);
    /* Report scheduling outliers. The retry check below runs without
     * a competing reader, and the watchdog still bounds the full drain. */
    if (elapsed_ms >= 500)
        fprintf(stderr, "Slow TUN drain: %.1f ms for %d packets\n", elapsed_ms, BURST);
    return NULL;
}

static int idle_tcp(struct openconnect_info *v, int *timeout, int readable)
{
    return 0;
}

#ifdef __APPLE__
static void check_stalled_retry(int remaining)
{
    int timeout;
    for (int i = 0; i < 12; i++) {
        timeout = 100;
        tun_mainloop(vpn, &timeout, 0, 0);
        assert(timeout >= 0 && timeout <= 10);
    }
    assert(timeout == 10 && vpn->incoming_queue.count == remaining);
}
#endif

static void burst(void)
{
    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    struct vpn_proto proto = *vpn->proto;
    proto.tcp_mainloop = idle_tcp;
    proto.vpn_close_session = NULL;
    vpn->proto = &proto;
    vpn->ip_info.mtu = PAYLOAD;
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, tun));
    assert(!openconnect_setup_tun_fd(vpn, tun[0]));
    unsigned char packet[PAYLOAD] = {0x45};
    while (write(tun[0], packet, 1) > 0) {}
    assert(errno == ENOBUFS || errno == EAGAIN || errno == EWOULDBLOCK);
#ifdef __APPLE__
    int enobufs = errno == ENOBUFS;
#endif
    for (int i = 0; i < BURST; i++) {
        memcpy(packet + PAYLOAD - sizeof(i), &i, sizeof(i));
        assert(!queue_new_packet(vpn, &vpn->incoming_queue, packet, PAYLOAD));
    }
#ifdef __APPLE__
    if (enobufs) {
        check_stalled_retry(BURST);

        /* Empty only the filler. The next pass makes progress and then
         * hits ENOBUFS again. A fixed delay here costs one sleep per
         * socketful. Leave every delivered packet for drain() to verify. */
        unsigned char buf[PAYLOAD + 4];
        ssize_t len;
        while ((len = recv(tun[1], buf, sizeof(buf), MSG_DONTWAIT)) > 0)
            assert(len == 1);
        assert(len < 0 && (errno == EAGAIN || errno == EWOULDBLOCK));
        int timeout = 100;
        tun_mainloop(vpn, &timeout, 0, 0);
        int remaining = vpn->incoming_queue.count;
        assert(remaining > 0 && remaining < BURST);
        assert(timeout == 0);
        check_stalled_retry(remaining);

        /* Productive passes skip the wait. The first idle retry should be short. */
        timeout = 100;
        tun_mainloop(vpn, &timeout, 0, 1);
        timeout = 100;
        tun_mainloop(vpn, &timeout, 0, 0);
        assert(timeout > 0 && timeout <= 2);
        assert(vpn->incoming_queue.count == remaining);
    } else
        puts("Darwin ENOBUFS retry check skipped: socket returned EAGAIN");
#endif
    cmd = openconnect_setup_cmd_pipe(vpn);
    assert(cmd >= 0);
    assert(!pthread_create(&thread, NULL, drain, NULL));
    assert(openconnect_mainloop(vpn, 0, 0) == -EINTR);
    assert(!pthread_join(thread, NULL));
    assert(!vpn->incoming_queue.count);
    openconnect_vpninfo_free(vpn);
    close(tun[0]);
    close(tun[1]);
}

int main(void)
{
    alarm(10);
    burst();
    run(NORMAL, SOCK_DGRAM);
    run(BLOCKED, SOCK_STREAM);
    run(BLOCKED, SOCK_DGRAM);
#ifdef HAVE_EPOLL
    run(REFUSED, SOCK_DGRAM);
#endif
    run(BUFFERED, SOCK_DGRAM);
    run(READABLE, SOCK_DGRAM);
    run(SWITCH, SOCK_STREAM);
    run(PAUSE, SOCK_DGRAM);
    run(DISCONNECT, SOCK_DGRAM);
    run(DROPPED, SOCK_DGRAM);
    return 0;
}
