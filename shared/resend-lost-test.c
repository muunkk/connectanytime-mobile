/* Packets sent into a connection that has died are lost. Run OpenConnect's own TUN, CSTP,
 * DTLS and main loops and check what is sent again after a reconnect: the last packet of
 * each TCP connection and each DNS query that may be lost, once, whole and in order, and
 * nothing after the VPN address changed. Only the TLS and DTLS record calls, the connect
 * itself and the clock are replaced. No network. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <openssl/ssl.h>

enum { MTU = 1294, MAX = 600, FIN = 1, SYN = 2, RST = 4, PSH = 8, ACK = 16 };
static struct openconnect_info *vpn;
static struct vpn_proto proto;
static int tun[2], cmd, failures, ssl_error, blocked, udp_blocked, heard_tls, heard_udp, over_udp;
static time_t clock_now = 1000000;
static struct { unsigned char data[1500]; int len; } made[MAX]; /* by the app, by ID */
static struct { int id, dtls; } out[4 * MAX];                   /* what left the phone */
static int nmade, nout, damaged;
static const char *addr4, *addr6; /* what the server gives at the next connect */
static int mtu, refuse, connects;

time_t time(time_t *t)
{
    if (t)
        *t = clock_now;
    return clock_now;
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

/* The server's answer to anything: a keepalive. */
int SSL_read(SSL *ssl, void *buf, int size)
{
    int dtls = ssl == vpn->dtls_ssl, *heard = dtls ? &heard_udp : &heard_tls;
    ssl_error = SSL_ERROR_WANT_READ;
    if (!*heard)
        return -1;
    *heard = 0;
    memcpy(buf, dtls ? "\7" : "STF\1\0\0\7", dtls ? 1 : 8);
    return dtls ? 1 : 8;
}

int SSL_get_error(const SSL *ssl, int ret)
{
    return ssl_error;
}

int SSL_write(SSL *ssl, const void *buf, int size)
{
    const unsigned char *p = buf;
    int dtls = ssl == vpn->dtls_ssl, head = dtls ? 1 : 8, type = dtls ? p[0] : p[6];
    unsigned char plain[1500];

    if (dtls ? udp_blocked : blocked) {
        ssl_error = SSL_ERROR_WANT_WRITE;
        return -1;
    }
    if (type != AC_PKT_DATA && type != AC_PKT_COMPRESSED)
        return size; /* a DPD request */
    p += head;
    int len = size - head;
    if (type == AC_PKT_COMPRESSED) {
        len = lzs_decompress(plain, sizeof plain, p, len);
        assert(len > 0);
        p = plain;
    }
    int id = p[0] >> 4 == 4 ? load_be16(p + 4) : load_be16(p + 2);
    assert(nout < 4 * MAX && id < nmade);
    if (made[id].len != len || memcmp(made[id].data, p, len))
        damaged++;
    out[nout].id = id;
    out[nout++].dtls = dtls;
    return size;
}

int SSL_do_handshake(SSL *ssl)
{
    return 1;
}

int SSL_session_reused(const SSL *ssl)
{
    return 1;
}

static SSL *new_ssl(void)
{
    SSL_CTX *ctx = SSL_CTX_new(TLS_client_method());
    SSL *ssl = SSL_new(ctx);
    assert(ssl);
    SSL_CTX_free(ctx);
    return ssl;
}

/* In place of the TLS handshake and CONNECT. */
static int connect_tls(struct openconnect_info *v)
{
    struct oc_vpn_option *opts = NULL;
    struct oc_ip_info ip = { .mtu = mtu };
    connects++;
    if (refuse)
        return -EPERM; /* 401: the session has ended */
    ip.addr = add_option_dup(&opts, "X-CSTP-Address", addr4, -1);
    ip.netmask = add_option_dup(&opts, "X-CSTP-Netmask", "255.255.255.0", -1);
    if (addr6)
        ip.netmask6 = add_option_dup(&opts, "X-CSTP-Address-IP6", addr6, -1);
    int ret = install_vpn_opts(v, opts, &ip);
    assert(!ret);
    v->ssl_fd = socket(AF_INET, SOCK_DGRAM, 0);
    assert(v->ssl_fd >= 0);
    v->https_ssl = new_ssl();
    monitor_fd_new(v, ssl);
    monitor_read_fd(v, ssl);
    v->ssl_times.last_rx = v->ssl_times.last_tx = time(NULL);
    return 0;
}

static void start_udp(int state)
{
    vpn->dtls_fd = socket(AF_INET, SOCK_DGRAM, 0);
    assert(vpn->dtls_fd >= 0);
    vpn->dtls_ssl = new_ssl();
    monitor_fd_new(vpn, dtls);
    monitor_read_fd(vpn, dtls);
    vpn->dtls_state = state;
    if (state == DTLS_ESTABLISHED)
        vpn->dtls_times.last_rx = vpn->dtls_times.last_tx = time(NULL);
}

static void start(void)
{
    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    proto = *vpn->proto;
    proto.tcp_connect = connect_tls;
    proto.vpn_close_session = NULL;
    vpn->proto = &proto;
    vpn->dtls_state = DTLS_DISABLED;
    addr4 = "192.0.2.1";
    addr6 = NULL;
    mtu = MTU;
    refuse = blocked = udp_blocked = heard_tls = heard_udp = over_udp = nmade = nout = damaged = connects = 0;
    assert(!connect_tls(vpn));
    int size = 1 << 20;
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, tun));
    for (int i = 0; i < 2; i++) {
        assert(!setsockopt(tun[i], SOL_SOCKET, SO_SNDBUF, &size, sizeof size));
        assert(!setsockopt(tun[i], SOL_SOCKET, SO_RCVBUF, &size, sizeof size));
    }
    assert(!openconnect_setup_tun_fd(vpn, tun[0]));
    cmd = openconnect_setup_cmd_pipe(vpn);
    assert(cmd >= 0);
}

static void stop(void)
{
    openconnect_vpninfo_free(vpn);
    close(tun[0]);
    close(tun[1]);
}

/* The app sends a packet. Returns its ID. */
static int packet(int v6, int protocol, int from, int to, int flags, const char *data, int size)
{
    unsigned char p[4 + 1500] = { 0, 0, 0, v6 ? AF_INET6 : AF_INET }; /* utun's prefix */
    unsigned char *ip = p + 4, *l4 = ip + (v6 ? 40 : 20);
    int id = nmade++, head = protocol == IPPROTO_TCP ? 20 : 8, len = l4 - ip + head + size;
    assert(id < MAX && len <= 1500);
    if (v6) {
        ip[0] = 0x60;
        store_be16(ip + 2, id);
        store_be16(ip + 4, head + size);
        ip[6] = protocol;
        memcpy(ip + 8, "\x20\x01\x0d\xb8\0\0\0\0\0\0\0\0\0\0\0\1", 16);
        memcpy(ip + 24, "\x20\x01\x0d\xb8\0\1\0\0\0\0\0\0\0\0\0\7", 16);
    } else {
        ip[0] = 0x45;
        store_be16(ip + 2, len);
        store_be16(ip + 4, id);
        ip[9] = protocol;
        memcpy(ip + 12, "\xc0\0\2\1\xc6\x33\x64\7", 8);
    }
    store_be16(l4, from);
    store_be16(l4 + 2, to);
    if (protocol == IPPROTO_TCP) {
        l4[12] = 5 << 4;
        l4[13] = flags;
    } else {
        store_be16(l4 + 4, 8 + size);
    }
    for (int i = 0; i < size; i++)
        l4[head + i] = data ? data[i] : id + i;
    memcpy(made[id].data, ip, len);
    made[id].len = len;
    assert(write(tun[1], p, len + 4) == len + 4);
    return id;
}

static int tcp(int port, int flags, int size)
{
    return packet(0, IPPROTO_TCP, port, 443, flags, NULL, size);
}

static int dns(int port, int query)
{
    char q[24] = { query >> 8, query, 1, 0, 0, 1 };
    return packet(0, IPPROTO_UDP, port, 53, 0, q, sizeof q);
}

/* What openconnect_mainloop() does each time round, without sleeping. */
static void turn(void)
{
    int timeout = 1000;
    for (int i = 0; i < 6; i++) {
        if (vpn->dtls_state > DTLS_DISABLED)
            dtls_mainloop(vpn, &timeout, 1);
        cstp_mainloop(vpn, &timeout, 1);
        tun_mainloop(vpn, &timeout, 1, 0);
    }
}

/* What the app's reconnect (OC_CMD_PAUSE) does, then the next time round. */
static void reconnect(void)
{
    openconnect_close_https(vpn, 0);
    if (vpn->dtls_state > DTLS_DISABLED)
        dtls_close(vpn);
    nout = blocked = 0;
    turn();
}

static void check(const char *name, const int *want, int count)
{
    int ok = nout == count && !damaged;
    for (int i = 0; ok && i < count; i++)
        ok = out[i].id == want[i] && out[i].dtls == over_udp;
    printf("%s: %d sent: %s\n", name, nout, ok ? "ok" : "FAILED");
    if (ok)
        return;
    failures++;
    printf("    wanted");
    for (int i = 0; i < count; i++)
        printf(" %d", want[i]);
    printf("\n    got   ");
    for (int i = 0; i < nout; i++)
        printf(" %d", out[i].id);
    printf("%s\n", damaged ? " (cut or damaged)" : "");
}
#define CHECK(name, ...) do { \
    int want[] = { __VA_ARGS__ }; \
    check(name, want, sizeof want / sizeof *want); \
} while (0)
#define CHECK_NONE(name) check(name, NULL, 0)

/* No copy of a packet may stay behind. */
static void check_wiped(const char *name)
{
    int left = 0;
#ifdef SENT_PKTS /* without the patch there are none */
    const unsigned char *copies = (const unsigned char *)vpn->sent.data;
    for (int i = 0; copies && i < SENT_PKTS * SENT_PKT_SIZE; i++) {
        unsigned char c = copies[i];
        left += c != 0 && c != 0x5a; /* clear_mem() writes one of these */
    }
    for (int i = 0; i < SENT_PKTS; i++)
        left += vpn->sent.order[i] != 0;
#endif
    printf("%s: %d bytes left: %s\n", name, left, left ? "FAILED" : "ok");
    failures += left != 0;
}

static void which_packets(void)
{
    start();
    int syn = tcp(1001, SYN, 0), query = dns(5001, 1);
    tcp(1002, ACK, 0);
    int request = tcp(1002, ACK | PSH, 300);
    packet(0, IPPROTO_UDP, 5002, 443, 0, NULL, 1000); /* QUIC */
    packet(0, IPPROTO_ICMP, 0x800, 0, 0, NULL, 56);
    packet(0, 50, 1, 2, 0, NULL, 200); /* ESP, from another VPN */
    int fin = tcp(1003, ACK | FIN, 0), over_tcp = packet(0, IPPROTO_TCP, 1004, 53, ACK | PSH, NULL, 40);
    turn();
    assert(nout == nmade);
    int fresh = tcp(1005, SYN, 0);
    reconnect();
    CHECK("TCP and DNS, before newer packets", syn, query, request, fin, over_tcp, fresh);
    int fresher = tcp(1006, SYN, 0);
    reconnect();
    CHECK("after a second drop, only what's new since", fresh, fresher);
    stop();

    start();
    tcp(1001, ACK | PSH, 100);
    tcp(1001, RST, 0);
    tcp(1002, SYN, 100); /* Fast Open */
    dns(5001, 7);
    int retry = dns(5002, 7), other = dns(5002, 8);
    turn();
    unsigned char fragment[4 + 60] = { 0, 0, 0, AF_INET, 0x45, 0, 0, 60, 0, 0, 0x20, 0, 64, 6 };
    store_be16(fragment + 8, nmade);
    memcpy(made[nmade].data, fragment + 4, 60);
    made[nmade++].len = 60;
    assert(write(tun[1], fragment, sizeof fragment) == sizeof fragment);
    turn();
    reconnect();
    CHECK("not a reset, data in a SYN, a fragment or a repeated query", retry, other);
    stop();
}

static void already_repeated(void)
{
    start();
    tcp(1001, SYN, 0);
    int query = dns(5001, 1);
    turn();
    blocked = 1;
    int stuck = tcp(1002, ACK | PSH, 500), again = tcp(1001, SYN, 0);
    turn(); /* TLS takes neither */
    reconnect();
    CHECK("a packet the app has sent again itself", stuck, query, again);
    stop();
}

static void answered(void)
{
    start();
    tcp(1001, ACK | PSH, 100);
    dns(5001, 1);
    turn();
    clock_now += 2;
    heard_tls = 1;
    turn();
    int late = tcp(1002, ACK | PSH, 100);
    turn();
    heard_tls = 1; /* too soon to be the answer */
    turn();
    reconnect();
    CHECK("only what the server hasn't answered since", late);
    stop();

    start();
    tcp(1001, SYN, 0);
    turn();
    clock_now++;
    int recent = tcp(1002, SYN, 0);
    turn();
    clock_now += 30;
    reconnect();
    CHECK("nothing older than 30 s", recent);
    tcp(1003, SYN, 0);
    turn();
    clock_now -= 3600;
    reconnect();
    CHECK_NONE("nothing from the future, if the clock was set back");
    clock_now += 3600;
    stop();
}

static void addresses(void)
{
    start();
    tcp(1001, SYN, 0);
    turn();
    addr4 = "192.0.2.9";
    reconnect();
    CHECK_NONE("nothing after a new IPv4 address");
    check_wiped("copies after a new address");
    int syn = tcp(1002, SYN, 0);
    turn();
    reconnect();
    CHECK("again once the address stays", syn);
    tcp(1003, SYN, 0);
    packet(1, IPPROTO_TCP, 1003, 443, SYN, NULL, 0); /* the VPN carries no IPv6 */
    turn();
    addr6 = "2001:db8::1/64";
    reconnect();
    CHECK_NONE("nothing after a first IPv6 address");
    int six[] = { packet(1, IPPROTO_TCP, 1004, 443, SYN, NULL, 0), packet(1, IPPROTO_UDP, 5004, 53, 0, NULL, 24) };
    turn();
    reconnect();
    check("IPv6", six, 2);
    packet(1, IPPROTO_TCP, 1005, 443, SYN, NULL, 0);
    tcp(1005, SYN, 0);
    turn();
    addr6 = "2001:db8::2/64";
    reconnect();
    CHECK_NONE("nothing after a new IPv6 address");
    stop();

    /* The app signs in or rejoins: OpenConnect starts from nothing. */
    start();
    tcp(1001, SYN, 0);
    turn();
    stop();
    start();
    reconnect();
    CHECK_NONE("nothing from an earlier session");
    stop();
}

static void limits(void)
{
    int ids[300], total = 0, first;
    start();
    for (int i = 0; i < 100; i++) {
        ids[i] = tcp(2000 + i, SYN, 0);
        turn();
    }
    reconnect();
    check("many connections: the newest 64", ids + 36, 64);
    for (int i = 0; i < 40; i++) {
        ids[i] = tcp(3000 + i, ACK, 1240); /* 1280 bytes each */
        turn();
    }
    reconnect();
    for (int i = 0; i < nout; i++)
        total += made[out[i].id].len;
    first = 40 - 32768 / 1280;
    check("large packets: the newest 32 KB", ids + first, 40 - first);
    assert(total <= 32768);

    /* A bulk upload mustn't push out the rest. */
    int syn = tcp(1001, SYN, 0), query = dns(5001, 1), last = 0;
    for (int i = 0; i < 200; i++) {
        last = tcp(1002, ACK, 1000);
        turn();
    }
    reconnect();
    CHECK("a bulk upload counts as one", syn, query, last);

    tcp(1001, ACK, 1240);
    int small = tcp(1002, ACK, 900);
    turn();
    mtu = 1200;
    reconnect();
    CHECK("not a packet that no longer fits", small);
    stop();

    start();
    vpn->cstp_compr = COMPR_LZS;
    vpn->deflate_pkt_size = 2048;
    vpn->deflate_pkt = alloc_pkt(vpn, vpn->deflate_pkt_size);
    memcpy(vpn->deflate_pkt->cstp.hdr, "STF\1\0\0\10", 8); /* AC_PKT_COMPRESSED */
    static const char text[600] = "zzzzzzzzzzzzzzzz";
    int packed = packet(0, IPPROTO_TCP, 1001, 443, ACK, text, sizeof text);
    turn();
    reconnect();
    CHECK("with compression", packed);
    stop();
}

/* DTLS sends the packets and TLS is idle. */
static void udp_only(void)
{
    start();
    start_udp(DTLS_ESTABLISHED);
    vpn->ssl_times.dpd = vpn->dtls_times.dpd = 5;
    dns(5001, 1);
    turn();
    clock_now += 6;
    heard_udp = heard_tls = 1;
    turn();
    int syn = tcp(1001, SYN, 0);
    dns(5002, 2);
    turn();
    assert(nout == 3 && out[2].dtls);
    nout = 0;
    clock_now += 6;
    heard_tls = 1; /* and UDP has missed its check */
    turn();
    clock_now += 5;
    turn();
    assert(connects == 1 && vpn->dtls_state == DTLS_SLEEPING);
    CHECK_NONE("UDP alone failed: not before it's back");
    int again = dns(5003, 2);
    turn();
    CHECK("the app itself, over TLS", again);
    nout = 0;
    vpn->dtls_cipher = strdup("AES128-SHA");
    vpn->ip_info.mtu = 576; /* too small to look for a smaller one */
#ifdef SENT_PKTS
    forget_answered(vpn); /* as the main loop does before it sleeps */
#endif
    start_udp(DTLS_CONNECTING);
    turn();
    CHECK_NONE("UDP back: not before the server is heard there");
    heard_udp = 1;
    turn();
    over_udp = 1;
    CHECK("then what only UDP lost", syn);
    assert(connects == 1);
    over_udp = 0;
    reconnect();
    CHECK("then TLS drops: only the newer one", again);
    stop();

    /* Usually both are dead and UDP is noticed first: keep it until TLS is back. */
    start();
    start_udp(DTLS_ESTABLISHED);
    vpn->ssl_times.dpd = vpn->dtls_times.dpd = 5;
    syn = tcp(1001, SYN, 0);
    turn();
    assert(nout == 1 && out[0].dtls);
    nout = 0;
    clock_now += 3;
    heard_tls = 1;
    turn();
    clock_now += 8;
    turn();
    assert(connects == 1 && vpn->dtls_state == DTLS_SLEEPING);
    CHECK_NONE("UDP dead, TLS silent");
    clock_now += 3;
    turn();
    assert(connects == 2);
    CHECK("then TLS dead too", syn);
    stop();
}

/* The real main loop, for what it does before it sleeps and when it ends. */
static int steps;

static int step(struct openconnect_info *v, int *timeout, int readable)
{
    static const char cancel = OC_CMD_CANCEL;
    steps++;
    if (steps == 5) {
        clock_now += 2;
        heard_tls = 1;
    } else if (steps == 10) {
        check_wiped("copies once the server has answered");
        tcp(1002, SYN, 0);
    } else if (steps == 15) {
        if (refuse)
            openconnect_close_https(v, 0);
        else
            assert(write(cmd, &cancel, 1) == 1);
    }
    int work = cstp_mainloop(v, timeout, readable || heard_tls);
    *timeout = MIN(*timeout, 1);
    return work;
}

static void ending(int ended_by_server)
{
    start();
    proto.tcp_mainloop = step;
    steps = 0;
    refuse = ended_by_server;
    tcp(1001, ACK | PSH, 200);
    int ret = openconnect_mainloop(vpn, 300, 10);
    assert(ret == (ended_by_server ? -EPERM : -EINTR));
    CHECK(ended_by_server ? "the server ended the session" : "Disconnect", 0, 1);
    check_wiped("copies after that");
    stop();
}

int main(void)
{
    which_packets();
    already_repeated();
    answered();
    addresses();
    limits();
    udp_only();
    ending(0);
    ending(1);
    printf("%s\n", failures ? "FAILED" : "resend-lost: all ok");
    return failures != 0;
}
