/* A VPN without IPv6 still takes the phone's IPv6 packets, so that they can't leak around
 * it. Run OpenConnect's own TUN loop and check what becomes of them: none goes to the
 * server; new connections, UDP and pings are refused at once, with an answer the sender's
 * network stack accepts; what must have no answer gets none; and answers are limited.
 * Then the same for random and damaged packets. No network. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <fcntl.h>

static int64_t clock_ms = 1000;
static int test_clock(clockid_t id, struct timespec *ts)
{
    ts->tv_sec = clock_ms / 1000;
    ts->tv_nsec = clock_ms % 1000 * 1000000;
    return 0;
}
#define clock_gettime test_clock
#include "mainloop.c"
#undef clock_gettime

enum { SYN = 2, RST = 4, ACK = 16, MTU = 1400 };
static struct openconnect_info *vpn;
static int tun[2], failures;
static unsigned char in[2048], out[2048]; /* the packet sent, and the answer */
static int in_len;

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void check(int ok, const char *what)
{
    if (!ok)
        failures++;
    if (!ok || !strstr(what, "random"))
        printf("%s: %s\n", ok ? "ok" : "FAILED", what);
}

static void send_tun(const void *data, int len)
{
    unsigned char frame[2100] = { 0, 0, 0, (*(const unsigned char *)data >> 4) == 6 ? AF_INET6 : AF_INET };
    memcpy(frame + 4, data, len);
    assert(write(tun[1], frame, len + 4) == len + 4);
}

static int answer(void)
{
    unsigned char frame[2100];
    ssize_t n = read(tun[1], frame, sizeof frame);
    if (n < 0)
        return 0;
    assert(n > 4 && frame[3] == AF_INET6);
    memcpy(out, frame + 4, n - 4);
    return n - 4;
}

/* Run the loop until it has nothing to do. Returns how many packets go to the server. */
static int run(void)
{
    int timeout = INT_MAX, sent = 0, worked;
    do {
        worked = tun_mainloop(vpn, &timeout, 1, 0);
        for (struct pkt *p; (p = dequeue_packet(&vpn->outgoing_queue)); sent++)
            free_pkt(vpn, p);
        monitor_read_fd(vpn, tun);
    } while (worked);
    return sent;
}

/* An IPv6 packet from the phone, in `in`: extension headers `ext`, then `len` bytes. */
static unsigned char *packet(const char *from, const char *to, int proto, int len,
                             const unsigned char *ext, int ext_len, int first)
{
    memset(in, 0, sizeof in);
    in[0] = 0x60;
    in[6] = ext_len ? first : proto;
    in[7] = 64;
    store_be16(in + 4, ext_len + len);
    assert(inet_pton(AF_INET6, from, in + 8) == 1 && inet_pton(AF_INET6, to, in + 24) == 1);
    if (ext_len)
        memcpy(in + 40, ext, ext_len);
    for (int i = 0; i < len; i++)
        in[40 + ext_len + i] = i * 7;
    in_len = 40 + ext_len + len;
    return in + 40 + ext_len;
}

static const char PHONE[] = "fd00:ca::1", SITE[] = "2001:db8::7";

static void tcp(const char *from, const char *to, int flags, int data)
{
    unsigned char *t = packet(from, to, IPPROTO_TCP, 24 + data, NULL, 0, 0);
    store_be16(t, 40000);
    store_be16(t + 2, 443);
    store_be32(t + 4, 0xfffffffe); /* so that the sequence number wraps */
    t[12] = 6 << 4;
    t[13] = flags;
}

static uint32_t sum(const unsigned char *p, int len, uint32_t s)
{
    for (int i = 0; i < len; i++)
        s += i & 1 ? p[i] : p[i] << 8;
    while (s >> 16)
        s = (s & 0xffff) + (s >> 16);
    return s;
}

/* Whether `out` is a whole packet from where `in` was going back to its sender. */
static int well_formed(int len)
{
    int body = load_be16(out + 4);
    return len >= 60 && len <= 1280 && body == len - 40 && out[0] == 0x60 && out[7] &&
        !memcmp(out + 8, in + 24, 16) && !memcmp(out + 24, in + 8, 16) &&
        sum(out + 40, body, sum(out + 8, 32, body + out[6])) == 0xffff;
}

static int is_reset(int len, uint32_t ack)
{
    return well_formed(len) && len == 60 && out[6] == IPPROTO_TCP && load_be16(out + 40) == 443 &&
        load_be16(out + 42) == 40000 && load_be32(out + 48) == ack && out[52] == 0x50 && out[53] == (RST | ACK);
}

static int is_unreachable(int len, int code)
{
    int quoted = MIN(in_len, 1280 - 48);
    return well_formed(len) && out[6] == IPPROTO_ICMPV6 && out[40] == 1 && out[41] == code &&
        !load_be32(out + 44) && len == 48 + quoted && !memcmp(out + 48, in, quoted);
}

/* Send `in` through the loop. Returns the answer's length, or -1 if `in` went to the server. */
static int ask(void)
{
    clock_ms += 1000;
    send_tun(in, in_len);
    if (run())
        return -1;
    int len = answer();
    assert(!answer());
    return len;
}

static void answered(void)
{
    static const unsigned char options[] = { 60, 0, 1, 4, 0, 0, 0, 0, IPPROTO_TCP, 0, 1, 4, 0, 0, 0, 0 };
    static const unsigned char first_part[] = { IPPROTO_UDP, 0, 0, 1, 1, 2, 3, 4 };

    tcp(PHONE, SITE, SYN, 0);
    check(is_reset(ask(), 0xffffffff), "a connection attempt is reset");
    tcp(PHONE, SITE, SYN | 0xc0, 0);
    check(is_reset(ask(), 0xffffffff), "so is one that offers ECN");
    tcp(PHONE, SITE, SYN, 300);
    check(is_reset(ask(), 0xffffffff + 300), "so is one with data (Fast Open), all of it acknowledged");
    tcp(PHONE, SITE, SYN, 1300);
    in_len = 600;
    check(is_reset(ask(), 0xffffffff + 1300), "so is one that was cut short");

    unsigned char *t = packet(PHONE, SITE, IPPROTO_TCP, 20, options, sizeof options, 0);
    store_be16(t, 40000);
    store_be16(t + 2, 443);
    store_be32(t + 4, 0);
    t[12] = 5 << 4;
    t[13] = SYN;
    check(is_reset(ask(), 1), "so is one behind extension headers");

    packet(PHONE, SITE, IPPROTO_UDP, 40, NULL, 0, 0);
    check(is_unreachable(ask(), 4), "UDP gets port unreachable");
    packet(PHONE, SITE, IPPROTO_UDP, 1201, NULL, 0, 0);
    check(is_unreachable(ask(), 4), "UDP too long to quote gets 1280 bytes of it");
    packet(PHONE, SITE, IPPROTO_UDP, 1500 - 40, NULL, 0, 0);
    in_len = MTU;
    check(is_unreachable(ask(), 4), "so does UDP that was cut short");
    packet(PHONE, SITE, IPPROTO_UDP, 40, first_part, sizeof first_part, 44);
    check(is_unreachable(ask(), 4), "so does the first fragment of UDP");
    packet(PHONE, SITE, IPPROTO_ICMPV6, 16, NULL, 0, 0)[0] = 128;
    check(is_unreachable(ask(), 1), "a ping gets administratively prohibited");
    packet(PHONE, SITE, 132, 16, NULL, 0, 0);
    check(is_unreachable(ask(), 1), "so does another protocol");
}

static void unanswered(void)
{
    static const struct { const char *from, *to; } bad[] = {
        { "::", SITE }, { "::1", SITE }, { "ff02::1", SITE }, { "fe80::1", SITE }, { "::ffff:10.0.0.1", SITE },
        { PHONE, "ff02::fb" }, { PHONE, "ff0e::1" }, { PHONE, "fe80::1" }, { PHONE, "::1" }, { PHONE, "::" },
    };
    static const int flags[] = { RST, RST | ACK, SYN | ACK, SYN | RST, ACK, ACK | 1, 1, 0 };
    static const int icmp[] = { 1, 2, 3, 4, 127, 129, 130, 131, 132, 133, 134, 135, 136, 137, 143 };
    static const unsigned char later_part[] = { IPPROTO_UDP, 0, 0, 8, 1, 2, 3, 4 };
    int wrong = 0;

    for (size_t i = 0; i < ARRAY_SIZE(bad); i++) {
        tcp(bad[i].from, bad[i].to, SYN, 0);
        wrong += !!ask();
        packet(bad[i].from, bad[i].to, IPPROTO_UDP, 40, NULL, 0, 0);
        wrong += !!ask();
    }
    check(!wrong, "no answer to or from an address that isn't one host's, and nothing sent on");
    wrong = 0;
    for (size_t i = 0; i < ARRAY_SIZE(flags); i++) {
        tcp(PHONE, SITE, flags[i], 0);
        wrong += !!ask();
    }
    check(!wrong, "nor to a reset or any TCP that isn't a new connection");
    wrong = 0;
    for (size_t i = 0; i < ARRAY_SIZE(icmp); i++) {
        packet(PHONE, SITE, IPPROTO_ICMPV6, 40, NULL, 0, 0)[0] = icmp[i];
        wrong += !!ask();
    }
    check(!wrong, "nor to ICMPv6 errors, or neighbour and router discovery");
    packet(PHONE, SITE, IPPROTO_UDP, 40, later_part, sizeof later_part, 44);
    check(!ask(), "nor to a later fragment");

    static const unsigned char ext[] = { IPPROTO_TCP, 1, 1, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
    unsigned char *t = packet(PHONE, SITE, IPPROTO_TCP, 20, ext, sizeof ext, 0);
    t[12] = 5 << 4;
    t[13] = SYN;
    int whole = in_len;
    wrong = 0;
    for (in_len = 1; in_len < whole; in_len++)
        wrong += !!ask();
    in_len = whole;
    check(!wrong && ask() == 60, "nor to one cut off before the end of its TCP header");
}

/* What the VPN offers decides, packet by packet: a reconnect can change it. */
static void with_ipv6(void)
{
    for (int i = 0; i < 4; i++) {
        vpn->ip_info.netmask6 = i & 1 ? "2001:db8:1::2/64" : NULL;
        tcp(PHONE, SITE, SYN, 0);
        int len = ask();
        check(i & 1 ? len == -1 : is_reset(len, 0xffffffff),
              i & 1 ? "with IPv6 on the VPN, it goes to the server" : "without, it is reset again");
    }
    vpn->ip_info.netmask6 = NULL;
    vpn->ip_info.addr6 = "2001:db8:1::2";
    check(ask() == -1, "an IPv6 address without a prefix length counts too");
    vpn->ip_info.addr6 = NULL;
}

/* IPv4 goes to the server whole and in order, whatever IPv6 is between it. */
static void with_ipv4(void)
{
    unsigned char v4[100] = { 0x45 };
    int next = 0, timeout = INT_MAX, wrong = 0;

    clock_ms += 10000;
    tcp(PHONE, SITE, SYN, 0);
    for (int i = 0; i < 100; i++) {
        v4[1] = i;
        send_tun(v4, sizeof v4);
        send_tun(in, in_len);
    }
    for (int i = 0; i < 100; i++) {
        tun_mainloop(vpn, &timeout, 1, 0);
        for (struct pkt *p; (p = dequeue_packet(&vpn->outgoing_queue)); next++) {
            wrong += p->len != sizeof v4 || p->data[0] != 0x45 || p->data[1] != next;
            free_pkt(vpn, p);
        }
        monitor_read_fd(vpn, tun);
    }
    int resets = 0;
    for (int len; (len = answer()); resets++)
        wrong += !is_reset(len, 0xffffffff);
    check(!wrong && next == 100 && resets == 100, "IPv4 between refused IPv6 goes out whole and in order");
}

static int burst(int n)
{
    int answers = 0, timeout = INT_MAX, most = 0;
    for (int sent = 0; sent < n;) {
        for (int i = 0; i < 100 && sent < n; i++, sent++)
            send_tun(in, in_len);
        for (int worked = 1; worked;) {
            worked = tun_mainloop(vpn, &timeout, 1, 0);
            int got = 0;
            while (answer())
                got++;
            most = MAX(most, got);
            for (struct pkt *p; (p = dequeue_packet(&vpn->outgoing_queue));)
                free_pkt(vpn, p);
            monitor_read_fd(vpn, tun);
            answers += got;
        }
    }
    check(most <= vpn->max_qlen, "one pass of the loop takes no more than it does of IPv4");
    return answers;
}

static void limits(void)
{
    clock_ms += 10000;
    tcp(PHONE, SITE, SYN, 0);
    check(burst(200) == 200, "200 connection attempts at once are all reset");
    check(burst(20000) == 200, "a flood of 20,000 more gets 200 resets");
    clock_ms += 1000;
    check(burst(20000) == 100, "and then 100 a second");
    packet(PHONE, SITE, IPPROTO_UDP, 40, NULL, 0, 0);
    check(burst(20000) == 400, "UDP has a limit of its own");

    /* The phone reads nothing: the answers waiting for it are limited too. */
    int timeout = INT_MAX, most = 0;
    unsigned char fill[1000] = { 0 };
    fcntl(tun[0], F_SETFL, O_NONBLOCK);
    while (write(tun[0], fill, sizeof fill) > 0) {}
    for (int i = 0; i < 2000; i++) {
        clock_ms += 1000;
        send_tun(in, in_len);
        tun_mainloop(vpn, &timeout, 1, 0);
        most = MAX(most, vpn->incoming_queue.count);
    }
    check(most > 0 && most <= 400, "at most 400 answers wait while the phone takes none");
    unsigned char frame[2100];
    do {
        while (read(tun[1], frame, sizeof frame) > 0) {}
        tun_mainloop(vpn, &timeout, 1, 0);
    } while (vpn->incoming_queue.head);
    while (read(tun[1], frame, sizeof frame) > 0) {}
}

/* Random packets: well-formed ones of every kind, most then damaged. Whatever is answered
 * has a correct answer, which itself gets none; and bytes past the packet's end, left in
 * the buffer by an earlier one, make no difference. */
static uint32_t seed = 1;
static uint32_t rnd(uint32_t n)
{
    seed ^= seed << 13;
    seed ^= seed >> 17;
    seed ^= seed << 5;
    return seed % n;
}

static void random_packets(int count)
{
    static const int kinds[] = { 0, 43, 44, 51, 60, IPPROTO_TCP, IPPROTO_UDP, IPPROTO_ICMPV6, 50, 59, 132 };
    static const char *const addrs[] = { PHONE, SITE, "2001:db8::9", "::", "ff02::1", "fe80::2" };
    int answers = 0, sent_on = 0, wrong = 0, loops = 0, stale = 0;

    for (int i = 0; i < count; i++) {
        unsigned char ext[200];
        int len = 0, first = kinds[rnd(ARRAY_SIZE(kinds))], kind = first;
        while ((kind < 6 || kind == 43 || kind == 44 || kind == 51 || kind == 60) && len < 100) {
            int size = kind == 44 ? 0 : rnd(3), next = kinds[rnd(ARRAY_SIZE(kinds))];
            memset(ext + len, 0, 32);
            ext[len] = next;
            ext[len + 1] = size;
            len += kind == 44 ? 8 : kind == 51 ? (size + 2) * 4 : (size + 1) * 8;
            kind = next;
        }
        unsigned char *l4 = packet(addrs[rnd(12) ? 0 : rnd(6)], addrs[rnd(12) ? 1 : rnd(6)], kind,
                                   rnd(8) ? rnd(100) : rnd(1200), ext, len, first);
        for (int j = 0; j < 20; j++)
            l4[j] = rnd(256);
        if (kind == IPPROTO_TCP && rnd(4)) {
            l4[12] = (5 + rnd(3)) << 4;
            l4[13] = SYN;
        } else if (kind == IPPROTO_ICMPV6 && rnd(2)) {
            l4[0] = 128;
        }
        for (int j = rnd(4); j; j--)
            in[rnd(4) ? rnd(MIN(in_len, 80)) : rnd(in_len)] = rnd(256);
        in[0] = 0x60 | (in[0] & 15);
        if (!rnd(4))
            in_len = 1 + rnd(in_len);
        in_len = MIN(in_len, MTU);

        unsigned char was[2048];
        int got[2];
        for (int pass = 0; pass < 2; pass++) {
            if (!vpn->tun_pkt) {
                vpn->tun_pkt = alloc_pkt(vpn, MTU);
                vpn->tun_pkt->len = MTU;
            }
            memset(vpn->tun_pkt->data, pass ? 0xff : 0, MTU);
            got[pass] = ask();
            if (!pass)
                memcpy(was, out, sizeof was);
        }
        sent_on += got[0] < 0 || got[1] < 0;
        stale += got[0] != got[1] || (got[0] > 0 && memcmp(was, out, got[0]));
        if (got[0] <= 0)
            continue;
        answers++;
        wrong += !well_formed(got[0]) ||
            !(out[6] == IPPROTO_TCP ? got[0] == 60 && out[53] == (RST | ACK)
                                    : is_unreachable(got[0], 1) || is_unreachable(got[0], 4));
        memcpy(in, out, in_len = got[0]);
        loops += !!ask();
    }
    printf("%d random packets: %d answered\n", count, answers);
    check(answers > count / 10 && answers < count, "some random packets are answered, and some not");
    check(!sent_on, "no random packet goes to the server");
    check(!wrong, "every answer to a random packet is correct");
    check(!loops, "no answer to a random packet is itself answered");
    check(!stale, "what was in the buffer before a random packet doesn't matter");
}

int main(int argc, char **argv)
{
    int size = 1 << 20;

    setvbuf(stdout, NULL, _IOLBF, 0);
    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn && !socketpair(AF_UNIX, SOCK_DGRAM, 0, tun));
    for (int i = 0; i < 2; i++) {
        assert(!setsockopt(tun[i], SOL_SOCKET, SO_SNDBUF, &size, sizeof size) &&
               !setsockopt(tun[i], SOL_SOCKET, SO_RCVBUF, &size, sizeof size) &&
               !fcntl(tun[i], F_SETFL, O_NONBLOCK));
    }
    vpn->ip_info.mtu = MTU;
    assert(!openconnect_setup_tun_fd(vpn, tun[0]));
    answered();
    unanswered();
    with_ipv6();
    with_ipv4();
    limits();
    if (argc > 2)
        seed = atoi(argv[2]);
    random_packets(argc > 1 ? atoi(argv[1]) : 20000);
    openconnect_vpninfo_free(vpn);
    printf("%s\n", failures ? "FAILED" : "Refused IPv6: all passed");
    return failures ? 1 : 0;
}
