/* A DNS packet lost inside the VPN costs an app one to five seconds, until the phone's
 * resolver asks again. Run OpenConnect's own TUN loop with a fake clock and check that it
 * asks again soon: the same packet to the same server, twice at most, within a budget, and
 * that the app gets each answer once and untouched. Then random and damaged packets, under
 * the address and undefined behaviour sanitizers. No network. */
#include <config.h>
#include <time.h>
static long long clock_ms = 1000000;
static int fake_clock(clockid_t id, struct timespec *ts)
{
    ts->tv_sec = clock_ms / 1000;
    ts->tv_nsec = clock_ms % 1000 * 1000000;
    return 0;
}
#define clock_gettime fake_clock
#include "mainloop.c"
#undef clock_gettime
#include <assert.h>
#include <stdio.h>

enum { V6 = 2, OTHER = 3, NAMES = 40000 }; /* servers 0 and 1 are IPv4 */
struct packet { unsigned char data[1500]; int len; };
static struct openconnect_info *vpn;
static struct packet sent[600], got[600]; /* to the VPN and to the app, since clear() */
static int app, nsent, ngot, timeout_ms, failures;

#define CHECK(what, ok) do { \
    if (!(ok)) { printf("FAILED line %d: %s\n", __LINE__, what); failures++; } } while (0)

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void clear(void)
{
    nsent = ngot = 0;
}

/* One pass of OpenConnect's TUN loop. */
static void pass(void)
{
    struct pkt *pkt;
    ssize_t len;

    timeout_ms = INT_MAX;
    tun_mainloop(vpn, &timeout_ms, 1, 0);
    while ((pkt = dequeue_packet(&vpn->outgoing_queue))) {
        assert(nsent < 600);
        memcpy(sent[nsent].data, pkt->data, pkt->len);
        sent[nsent++].len = pkt->len;
        free_pkt(vpn, pkt);
    }
    while ((len = recv(app, got[ngot].data, sizeof got[0].data, MSG_DONTWAIT)) > 0) {
        got[ngot++].len = len;
        assert(ngot < 600);
    }
}

/* Lets time pass the way the main loop does, a pass at each timeout. */
static void wait_ms(long long ms)
{
    for (long long end = clock_ms + ms; clock_ms < end;) {
        clock_ms += MIN(end - clock_ms, MAX(1, timeout_ms));
        pass();
    }
}

static struct packet udp(int from_vpn, int server, int port, const void *data, int len)
{
    static const unsigned char me4[] = { 10, 9, 0, 2 }, me6[16] = { 0xfd, 9, [15] = 2 };
    struct packet p = { .len = (server == V6 ? 40 : 20) + 8 + len };
    unsigned char s4[] = { 10, 9, 9, 1 + server }, s6[16] = { 0xfd, 9, [15] = 53 };
    unsigned char *l4 = p.data + p.len - len - 8;

    if (server == V6) {
        p.data[0] = 0x60;
        store_be16(p.data + 4, 8 + len);
        p.data[6] = IPPROTO_UDP;
        memcpy(p.data + (from_vpn ? 24 : 8), me6, 16);
        memcpy(p.data + (from_vpn ? 8 : 24), s6, 16);
    } else {
        p.data[0] = 0x45;
        store_be16(p.data + 2, p.len);
        p.data[9] = IPPROTO_UDP;
        memcpy(p.data + (from_vpn ? 16 : 12), me4, 4);
        memcpy(p.data + (from_vpn ? 12 : 16), s4, 4);
    }
    store_be16(l4, from_vpn ? 53 : port);
    store_be16(l4 + 2, from_vpn ? port : 53);
    store_be16(l4 + 4, 8 + len);
    store_be16(l4 + 6, 0x1234); /* passed on as it is */
    memcpy(l4 + 8, data, len);
    return p;
}

static struct packet dns(int from_vpn, int server, int port, int id, int name, int rcode)
{
    unsigned char d[100] = { id >> 8, id, from_vpn ? 0x81 : 1, from_vpn ? 0x80 | rcode : 0, 0, 1 };
    int n = 12 + snprintf((char *)d + 12, 80, "%c%06d%cexample", 6, name, 7) + 1;

    d[n + 1] = d[n + 3] = 1;
    n += 4;
    if (from_vpn && !rcode) {
        d[7] = 1;
        memcpy(d + n, "\xc0\x0c\0\1\0\1\0\0\0\x3c\0\4\x0a\1\1\1", 16);
        n += 16;
    }
    return udp(from_vpn, server, port, d, n);
}

static void from_app(struct packet p)
{
    assert(send(app, p.data, p.len, 0) == p.len);
    pass();
}

static void from_vpn(struct packet p)
{
    assert(!queue_new_packet(vpn, &vpn->incoming_queue, p.data, p.len));
    pass();
}

static int same(const struct packet *a, struct packet b)
{
    return a->len == b.len && !memcmp(a->data, b.data, b.len);
}

/* The simplest lookup: port, ID and name are all n. */
#define ASK(server, n) dns(0, server, n, n, n, 0)
#define ANSWER(server, n) dns(1, server, n, n, n, 0)

static void answered(int server, int n, int ms)
{
    from_app(ASK(server, n));
    wait_ms(ms);
    from_vpn(ANSWER(server, n));
}

static void start(void)
{
    int fds[2], size = 1 << 20;

    if (vpn)
        openconnect_vpninfo_free(vpn);
    close(app);
    vpn = openconnect_vpninfo_new("test", NULL, NULL, NULL, quiet, NULL);
    assert(vpn && !openconnect_set_protocol(vpn, "anyconnect"));
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, fds));
    for (int i = 0; i < 2; i++) {
        setsockopt(fds[i], SOL_SOCKET, SO_SNDBUF, &size, sizeof size);
        setsockopt(fds[i], SOL_SOCKET, SO_RCVBUF, &size, sizeof size);
        fcntl(fds[i], F_SETFL, O_NONBLOCK);
    }
    app = fds[1];
    vpn->script_tun = 1; /* no address family before each packet */
    vpn->tun_fd = fds[0];
    vpn->max_qlen = 200;
    vpn->ip_info.mtu = 1400;
    vpn->ip_info.addr = "10.9.0.2";
    vpn->ip_info.netmask6 = "fd09::2/64";
    vpn->ip_info.dns[0] = "10.9.9.1";
    vpn->ip_info.dns[1] = "10.9.9.2";
    vpn->ip_info.dns[2] = "fd09::35";
    monitor_fd_new(vpn, tun);
    monitor_read_fd(vpn, tun);
    clear();
    pass();
}

static void lost(int server)
{
    struct packet other = udp(1, OTHER, 7, "hello", 5);

    /* The first one: nothing is known about the server yet. */
    start();
    from_app(ASK(server, 1));
    CHECK("the query goes out as it is", nsent == 1 && same(&sent[0], ASK(server, 1)));
    CHECK("the timer is set", timeout_ms == 400);
    wait_ms(399);
    CHECK("not before its time", nsent == 1);
    wait_ms(1);
    CHECK("asks again, the same packet", nsent == 2 && same(&sent[1], ASK(server, 1)));
    wait_ms(40);
    from_vpn(ANSWER(server, 1));
    CHECK("the app gets the answer as it is", ngot == 1 && same(&got[0], ANSWER(server, 1)));
    CHECK("no timer is left", timeout_ms == INT_MAX);
    wait_ms(20000);
    CHECK("nothing more", nsent == 2 && ngot == 1);

    /* Once the server is known to be quick, and every slot has been used. */
    for (int i = 0; i < 300; i++)
        answered(server, 1000 + i, 40);
    clear();
    from_app(ASK(server, 100));
    wait_ms(119);
    CHECK("not before its time", nsent == 1);
    wait_ms(1);
    CHECK("asks again after 120 ms", nsent == 2);
    from_vpn(other);
    wait_ms(240);
    CHECK("and after 240 more", nsent == 3 && same(&sent[2], ASK(server, 100)));
    wait_ms(20000);
    CHECK("and never again", nsent == 3);

    /* If nothing at all comes through the VPN any more, only once. A packet that was already
     * on its way doesn't count. */
    clear();
    from_app(ASK(server, 101));
    wait_ms(50);
    from_vpn(other);
    wait_ms(20000);
    CHECK("once while the VPN is silent", nsent == 2);
}

static void answers(void)
{
    /* In time: no repeat, no timer left. */
    start();
    answered(0, 1, 40);
    CHECK("one query, one answer", nsent == 1 && ngot == 1 && same(&got[0], ANSWER(0, 1)));
    CHECK("no timer is left", timeout_ms == INT_MAX);
    wait_ms(20000);
    CHECK("nothing more", nsent == 1);

    /* Late: the answer to our copy is dropped, even after the same port and ID are used for
     * another name, which gets its own. */
    clear();
    answered(0, 2, 500);
    CHECK("asked twice", nsent == 2);
    from_app(dns(0, 0, 2, 2, 3, 0));
    from_vpn(ANSWER(0, 2));
    CHECK("the second answer is dropped", ngot == 1);
    from_vpn(dns(1, 0, 2, 2, 3, 0));
    CHECK("the other query gets its own", ngot == 2 && same(&got[1], dns(1, 0, 2, 2, 3, 0)));

    /* The phone asks again itself: it gets what it would have had without us. */
    clear();
    from_app(ASK(1, 4));
    wait_ms(1000);
    int before = nsent;
    from_app(ASK(1, 4));
    CHECK("the phone's own repeat goes out", nsent == before + 1);
    wait_ms(8000);
    CHECK("three queries and at most two of them ours", nsent <= 4);
    for (int i = 0, queries = nsent; i < queries; i++)
        from_vpn(ANSWER(1, 4));
    CHECK("an answer each time it asked", ngot == 2);

    /* What the server says is passed on, whatever it is, and ends the wait. */
    for (int rcode = 1; rcode < 16; rcode++) {
        start();
        from_app(ASK(0, 5));
        from_vpn(dns(1, 0, 5, 5, 5, rcode));
        wait_ms(20000);
        CHECK("passed on at once", nsent == 1 && ngot == 1 && same(&got[0], dns(1, 0, 5, 5, 5, rcode)));
    }

    /* Anything else isn't an answer: passed on as before, and we go on waiting. */
    struct packet wrong[] = {
        dns(1, 1, 6, 6, 6, 0), dns(1, OTHER, 6, 6, 6, 0), dns(1, 0, 7, 6, 6, 0),
        dns(1, 0, 6, 7, 6, 0), dns(1, 0, 6, 6, 7, 0), dns(1, 0, 6, 6, 6, 0),
        dns(1, 0, 6, 6, 6, 0), dns(1, 0, 6, 6, 6, 0),
    };
    wrong[5].data[30] &= 0x7f; /* not an answer */
    wrong[6].data[19]++;       /* for another address */
    wrong[7].data[33] = 0;     /* no question */
    for (int i = 0; i < 8; i++) {
        start();
        from_app(ASK(0, 6));
        from_vpn(wrong[i]);
        CHECK("passed on as before", ngot == 1 && same(&got[0], wrong[i]));
        wait_ms(400);
        CHECK("still asks again", nsent == 2);
        from_vpn(ANSWER(0, 6));
        CHECK("still gets its answer", ngot == 2 && same(&got[1], ANSWER(0, 6)));
    }

    /* Not written at once, because the phone is busy: still delivered, once. */
    start();
    from_app(ASK(0, 8));
    wait_ms(500);
    int filled = 0;
    while (write(vpn->tun_fd, "x", 1) == 1 || errno == EINTR)
        filled++;
    assert(!queue_new_packet(vpn, &vpn->incoming_queue, ANSWER(0, 8).data, ANSWER(0, 8).len));
    tun_mainloop(vpn, &timeout_ms, 0, 0);
    assert(filled && vpn->incoming_queue.count == 1);
    while (recv(app, got[0].data, sizeof got[0].data, MSG_DONTWAIT) > 0) {}
    pass();
    CHECK("delivered after waiting", ngot == 1 && same(&got[0], ANSWER(0, 8)));
    from_vpn(ANSWER(0, 8));
    CHECK("the second one is dropped", ngot == 1);
}

static void budget(void)
{
    /* A page asks a dead server for 100 names; other traffic flows. */
    start();
    for (int i = 0; i < 100; i++)
        from_app(ASK(0, 100 + i));
    from_vpn(udp(1, OTHER, 7, "hello", 5));
    wait_ms(20000);
    CHECK("16 repeats for 100 queries", nsent == 116);
    for (int i = 0; i < 100; i++) {
        from_app(ASK(0, 300 + i));
        wait_ms(1000);
    }
    CHECK("then none", nsent == 216);
    clear();
    from_app(ASK(1, 1));
    wait_ms(400);
    CHECK("another server has its own budget", nsent == 2);

    /* It's back: each four answers in time allow one more. */
    wait_ms(20000);
    for (int i = 0; i < 8; i++)
        answered(0, 500 + i, 40);
    clear();
    for (int i = 0; i < 10; i++)
        from_app(ASK(0, 600 + i));
    wait_ms(20000);
    CHECK("two repeats after eight answers", nsent == 12);

    /* A slow server: the wait grows past it, so a page isn't asked for twice. */
    for (int ms = 300; ms <= 2400; ms *= 2) {
        start();
        for (int i = 0; i < 100; i++)
            from_app(ASK(0, 100 + i));
        wait_ms(ms);
        for (int i = 0; i < 100; i++)
            from_vpn(ANSWER(0, 100 + i));
        CHECK("16 repeats at most", nsent <= 116);
        CHECK("every query is answered once", ngot == 100);
        clear();
        for (int i = 0; i < 100; i++)
            from_app(ASK(0, 300 + i));
        wait_ms(ms);
        CHECK("none once it's known", nsent == 100);
    }
}

static void left_alone(void)
{
    struct packet p[] = {
        dns(0, OTHER, 1, 1, 1, 0), /* a server the VPN didn't give */
        dns(0, 0, 1, 1, 1, 0), dns(0, 0, 1, 1, 1, 0), dns(0, 0, 1, 1, 1, 0),
        dns(0, 0, 1, 1, 1, 0), dns(0, 0, 1, 1, 1, 0), dns(0, 0, 1, 1, 1, 0),
        dns(0, 0, 1, 1, 1, 0),
    };
    p[1].data[6] = 0x20;                    /* a fragment */
    p[2].data[9] = IPPROTO_TCP;
    store_be16(p[3].data + 22, 853);
    p[4].data[30] = 5 << 3;                 /* an update */
    p[5].data[33] = 2;                      /* two questions */
    p[6].data[40] = 200;                    /* a name that leaves the packet */
    p[7].len = 28 + 12;                     /* cut */

    start();
    for (int i = 0; i < 8; i++)
        from_app(p[i]);
    wait_ms(20000);
    CHECK("each once", nsent == 8);
    CHECK("no timer", timeout_ms == INT_MAX);
}

static void changed(int what)
{
    start();
    from_app(ASK(0, 1));
    answered(0, 2, 40);
    clear();
    if (what == 0)
        vpn->ip_info.addr = "10.9.0.3";
    else if (what == 1)
        vpn->ip_info.netmask6 = "fd09::3/64";
    else if (what == 2)
        vpn->ip_info.dns[1] = NULL;
    else
        vpn->ip_info.dns[0] = "10.9.9.4";
    wait_ms(20000);
    CHECK("nothing goes to the old servers or from the old address", !nsent);
    from_vpn(ANSWER(0, 1));
    CHECK("a late answer is passed on as before", ngot == 1);
}

static int rnd(int n)
{
    static unsigned seed = 1;
    seed = seed * 1103515245 + 12345;
    return (seed >> 8) % n;
}

/* Queries, answers in any order, damaged packets, and changes of server. */
static void random_packets(int steps)
{
    static struct { int port, id, name, server, asked, told; } open[64];
    int n = 0, asked = 0, copies = 0;

    start();
    for (int i = 0; i < steps; i++) {
        int k = rnd(100), o = rnd(64);

        clear();
        if (k < 40) {
            o = n++ % 64;
            open[o].port = rnd(3) ? rnd(65536) : 1000;
            open[o].id = rnd(3) ? rnd(65536) : 7;
            open[o].name = i % NAMES;
            open[o].server = rnd(3);
            open[o].asked = 1;
            open[o].told = 0;
            from_app(dns(0, open[o].server, open[o].port, open[o].id, open[o].name, 0));
            asked++;
            copies += nsent - 1;
        } else if (k < 80 && open[o].asked) {
            struct packet p = dns(1, open[o].server, open[o].port, open[o].id, open[o].name, rnd(4) ? 0 : rnd(16));
            from_vpn(p);
            copies += nsent;
            CHECK("untouched or not at all", !ngot || (ngot == 1 && same(&got[0], p)));
            CHECK("the first answer always gets there", ngot || open[o].told);
            open[o].told = 1;
        } else if (k < 95) {
            struct packet p = dns(rnd(2), rnd(3), 1000, 7, rnd(NAMES), 0);
            int app_sent = rnd(2);
            for (int j = rnd(6); j; j--)
                p.data[rnd(p.len)] = rnd(256);
            if (!rnd(3))
                p.len = 1 + rnd(p.len);
            if (app_sent)
                from_app(p);
            else
                from_vpn(p);
            CHECK("goes on as it is", !app_sent || same(&sent[0], p));
        } else if (k < 96) {
            vpn->ip_info.dns[1] = vpn->ip_info.dns[1] ? NULL : "10.9.9.2";
            memset(open, 0, sizeof open);
        } else {
            wait_ms(rnd(700));
            copies += nsent;
        }
        clock_ms += rnd(30);
    }
    printf("random: %d steps, %d queries, %d repeats\n", steps, asked, copies);
    CHECK("some repeats", copies > steps / 1000);
    CHECK("not more than the budget", copies < asked);
}

int main(int argc, char **argv)
{
    lost(0);
    lost(V6);
    answers();
    budget();
    left_alone();
    for (int what = 0; what < 4; what++)
        changed(what);
    if (failures) {
        printf("%d checks failed\n", failures);
        return 1;
    }
    random_packets(argc > 1 ? atoi(argv[1]) : 100000);
    openconnect_vpninfo_free(vpn);
    printf("dns-retry-test: %s\n", failures ? "FAILED" : "OK");
    return failures != 0;
}
