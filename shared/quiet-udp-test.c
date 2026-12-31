/* What happens when the VPN's UDP connection goes silent while an app waits for answers, in
 * OpenConnect's own main loop. Only the TLS and DTLS calls, the poll and the clock are
 * replaced: time passes when the poll waits, so this takes no real time and always goes the
 * same way. The server answers each packet over the connection it came by. No network. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <poll.h>
#include <time.h>
#include <openssl/ssl.h>

enum { MTU = 1294, MAX_EVENTS = 4096, MAX_PACKETS = 40000, MAX_CONNS = 400 };

struct path {
    const char *name;
    int rtt;
    double kill_udp, kill_tls;      /* when the connections open at that time die, in ms */
    double udp_blocked;             /* from then on, no UDP gets through at all */
    double stall_at, stall_for, stall_every;
    double nap_at, nap_for;         /* the device sleeps, and packets are lost */
    double pause_at, pause_for;     /* the app sends nothing */
    int gap;                        /* the app sends this often: 200 ms if 0 */
    enum { ANSWERED, ONE_WAY, IDLE } app;
    double rtt_later;               /* the round trip from kill_udp on, if not 0 */
    double seconds;                 /* 60 if 0 */
    /* What must come out: */
    int longest;                    /* most ms from sending until something is answered */
    int hellos_min, hellos_max;     /* DTLS handshakes after the first */
    int tls_max;                    /* new TLS connections */
    int asks_per_minute;            /* DPD requests over UDP, at most */
};

struct conn { SSL *ssl; int fd, open, up; double born, done, next_try; int tries; };
struct event { double at; int to_server, conn, len, type, seq; };

static const struct path *path;
static double gap;
static struct openconnect_info *vpn;
static struct vpn_proto proto;
static struct sockaddr_in peer;
static double now, next_app, end, waiting_since, longest, sleep_done, tcp_until[2];
static struct conn conns[MAX_CONNS];
static struct event events[MAX_EVENTS];
static int nconns, nevents, tls_conn, tun[2], cmd, sent, answered, twice, hellos, tls_new, asks, wakeups;
static int ssl_error, failures;
static unsigned char seen[MAX_PACKETS];

static void quiet(void *ctx, int level, const char *fmt, ...) {}

time_t time(time_t *out)
{
    time_t t = 1000000 + (time_t)(now / 1000);
    if (out) *out = t;
    return t;
}

int gettimeofday(struct timeval *restrict tv, void *restrict zone)
{
    tv->tv_sec = time(NULL);
    tv->tv_usec = (int)((now - (long)(now / 1000) * 1000.0) * 1000);
    return 0;
}

int clock_gettime(clockid_t clock, struct timespec *out)
{
    out->tv_sec = 5000 + (long)(now / 1000);
    out->tv_nsec = (long)((now - (long)(now / 1000) * 1000.0) * 1e6);
    return 0;
}

static double rtt(void)
{
    return path->rtt_later && now >= path->kill_udp ? path->rtt_later : path->rtt;
}

/* The end of the stall at that time, or 0 */
static double stalled(double at)
{
    double from = path->stall_at;
    if (path->nap_for && at >= path->nap_at && at < path->nap_at + path->nap_for) return path->nap_at + path->nap_for;
    if (!path->stall_for || at < from) return 0;
    if (path->stall_every) from += (long)((at - from) / path->stall_every) * path->stall_every;
    return at < from + path->stall_for ? from + path->stall_for : 0;
}

static int dead(const struct conn *c)
{
    double kill = c == &conns[tls_conn] ? path->kill_tls : path->kill_udp;
    if (c != &conns[tls_conn] && path->udp_blocked && now >= path->udp_blocked) return 1;
    return kill && !path->rtt_later && now >= kill && c->born < kill;
}

static void later(double at, int to_server, int conn, int len, int type, int seq)
{
    assert(nevents < MAX_EVENTS);
    events[nevents++] = (struct event){ at, to_server, conn, len, type, seq };
}

/* TCP sends again what a stall swallowed, the later the longer it lasted, and what follows
 * has to wait for it. UDP doesn't. */
static void carry(int to_server, int conn, int len, int type, int seq)
{
    double at = now, up = stalled(now);
    if (dead(&conns[conn])) return;
    if (up) {
        if (conn != tls_conn) return;
        at = up + (up - now) / 2;
    }
    at += rtt() / 2;
    if (conn == tls_conn) at = tcp_until[to_server] = MAX(at, tcp_until[to_server]);
    later(at, to_server, conn, len, type, seq);
}

static int find(const SSL *ssl)
{
    for (int i = nconns - 1; i >= 0; i--)
        if (conns[i].open && conns[i].ssl == ssl) return i;
    return -1;
}

static int add(SSL *ssl, int fd)
{
    assert(nconns < MAX_CONNS);
    conns[nconns] = (struct conn){ .ssl = ssl, .fd = fd, .born = now, .open = 1 };
    return nconns++;
}

int SSL_get_error(const SSL *ssl, int ret) { return ssl_error; }
int SSL_session_reused(const SSL *ssl) { return 1; }

/* Two round trips, because the server asks for a cookie first. OpenSSL starts again after 1,
 * 2, 4 s if nothing comes back. */
int SSL_do_handshake(SSL *ssl)
{
    int i = find(ssl);
    if (i < 0) {
        i = add(ssl, SSL_get_fd(ssl));
        if (i > 1) hellos++;
    }
    struct conn *c = &conns[i];
    if (!c->done && now >= c->next_try) {
        if (!stalled(now) && !dead(c)) c->done = now + 2 * rtt();
        else c->next_try = now + (1000 << c->tries++);
    }
    if (c->done && now >= c->done && !dead(c)) return c->up = 1;
    ssl_error = SSL_ERROR_WANT_READ;
    return -1;
}

void SSL_free(SSL *ssl) { int i = find(ssl); if (i >= 0) conns[i].open = 0; }

int SSL_write(SSL *ssl, const void *buf, int size)
{
    const unsigned char *p = buf;
    int i = find(ssl), seq = 0, tls = i == tls_conn;
    assert(i >= 0);
    int type = tls ? p[6] : p[0], head = tls ? 8 : 1;
    if (type == AC_PKT_DATA) memcpy(&seq, p + head + 20, 4);
    if (!tls && type == AC_PKT_DPD_OUT && size == 1) asks++;
    carry(1, i, size - head, type, seq);
    return size;
}

static int arrived(int conn)
{
    int first = -1;
    for (int i = 0; i < nevents; i++)
        if (!events[i].to_server && events[i].conn == conn && events[i].at <= now &&
            (first < 0 || events[i].at < events[first].at)) first = i;
    return first;
}

/* An IP packet with its number in it */
static void make(unsigned char *p, int len, int seq)
{
    memset(p, 0, len);
    p[0] = 0x45;
    store_be16(p + 2, len);
    memcpy(p + 20, &seq, 4);
}

int SSL_read(SSL *ssl, void *buf, int size)
{
    int conn = find(ssl), i = arrived(conn), head = conn == tls_conn ? 8 : 1;
    if (i < 0) {
        ssl_error = SSL_ERROR_WANT_READ;
        return -1;
    }
    unsigned char p[8 + MTU] = { 0 };
    struct event e = events[i];
    events[i] = events[--nevents];
    if (e.type == AC_PKT_DATA) make(p + head, e.len, e.seq);
    if (head == 8) {
        memcpy(p, "STF\1", 4);
        store_be16(p + 4, e.len);
        p[6] = e.type;
    } else {
        p[0] = e.type;
    }
    assert(e.len + head <= size);
    memcpy(buf, p, e.len + head);
    return e.len + head;
}

static void serve(void)
{
    for (int i = 0; i < nevents; i++) {
        struct event e = events[i];
        if (!e.to_server || e.at > now) continue;
        events[i--] = events[--nevents];
        if (e.type == AC_PKT_DPD_OUT) carry(0, e.conn, e.len, AC_PKT_DPD_RESP, 0);
        if (e.type != AC_PKT_DATA) continue;
        twice += seen[e.seq]++ > 0;
        if (path->app == ANSWERED) carry(0, e.conn, 100, AC_PKT_DATA, e.seq);
        else { answered++; waiting_since = 0; }
    }
}

static void app(void)
{
    unsigned char b[4 + MTU] = { 0, 0, 0, AF_INET };
    while (read(tun[1], b, sizeof b) > 0) {
        answered++;
        if (waiting_since && now - waiting_since > longest) longest = now - waiting_since;
        waiting_since = 0;
    }
    if (path->app == IDLE || now < next_app) return;
    next_app = now + gap;
    if (now >= path->pause_at && now < path->pause_at + path->pause_for) return;
    make(b + 4, 100, sent);
    b[3] = AF_INET;
    assert(sent < MAX_PACKETS && write(tun[1], b, 104) == 104);
    if (!waiting_since) waiting_since = now;
    sent++;
}

static int ready_fd(int fd)
{
    struct pollfd p = { .fd = fd, .events = POLLIN };
    for (int i = nconns - 1; i >= 0; i--)
        if (conns[i].open && conns[i].fd == fd)
            return arrived(i) >= 0 || (conns[i].done && !conns[i].up && now >= conns[i].done && !dead(&conns[i]));
    return (fd == tun[0] || fd == vpn->cmd_fd) && poll(&p, 1, 0) == 1;
}

int select(int nfds, fd_set *restrict r, fd_set *restrict w, fd_set *restrict e, struct timeval *restrict tv)
{
    double until = tv ? now + tv->tv_sec * 1000.0 + tv->tv_usec / 1000.0 : 1e12;
    fd_set want = *r;
    int ready = 0;

    FD_ZERO(r);
    if (w) FD_ZERO(w);
    if (e) FD_ZERO(e);
    for (;;) {
        serve();
        if (now >= end && write(cmd, "x", 1) == 1) end = 1e13;
        else if (end < 1e12) app();
        for (int fd = 0; fd < nfds; fd++)
            if (FD_ISSET(fd, &want) && ready_fd(fd)) {
                FD_SET(fd, r);
                ready++;
            }
        if (ready || now >= until) {
            wakeups++;
            return ready;
        }
        double next = until;
        for (int i = 0; i < nevents; i++)
            if (events[i].at > now && events[i].at < next) next = events[i].at;
        for (int i = 0; i < nconns; i++)
            if (conns[i].open && conns[i].done > now && conns[i].done < next) next = conns[i].done;
        if (path->app != IDLE && next_app > now && next_app < next) next = next_app;
        if (end > now && end < next) next = end;
        /* Asleep: nothing runs, and what arrives meanwhile is lost. */
        if (path->nap_for && !sleep_done && next >= path->nap_at) {
            next = sleep_done = path->nap_at + path->nap_for;
            next_app = next;
            waiting_since = 0;
            for (int i = 0; i < nevents; i++) if (events[i].at < next) events[i--] = events[--nevents];
        }
        now = next;
    }
}

static SSL *new_ssl(void)
{
    SSL_CTX *ctx = SSL_CTX_new(TLS_client_method());
    SSL *ssl = SSL_new(ctx);
    assert(ssl);
    SSL_CTX_free(ctx);
    return ssl;
}

static int tls_connect(struct openconnect_info *vpninfo)
{
    if (vpninfo->ssl_fd >= 0 || nconns) {
        now += 4 * rtt(); /* TCP, TLS and the CONNECT request */
        if (stalled(now)) now = stalled(now);
        tls_new++;
    }
    vpninfo->https_ssl = new_ssl();
    vpninfo->ssl_fd = socket(AF_INET, SOCK_DGRAM, 0);
    monitor_fd_new(vpninfo, ssl);
    monitor_read_fd(vpninfo, ssl);
    tls_conn = add(vpninfo->https_ssl, vpninfo->ssl_fd);
    tcp_until[0] = tcp_until[1] = 0;
    vpninfo->ssl_times.last_rekey = vpninfo->ssl_times.last_rx = vpninfo->ssl_times.last_tx = time(NULL);
    return 0;
}

static void run(const struct path *p)
{
    double seconds = p->seconds ? p->seconds : 60;
    path = p;
    gap = p->gap ? p->gap : 200;
    nconns = nevents = sent = answered = twice = hellos = tls_new = asks = wakeups = 0;
    now = next_app = waiting_since = longest = sleep_done = 0;
    end = seconds * 1000;
    memset(seen, 0, sizeof seen);

    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    proto = *vpn->proto;
    proto.vpn_close_session = NULL;
    proto.tcp_connect = tls_connect;
    vpn->proto = &proto;
    peer = (struct sockaddr_in){ .sin_family = AF_INET, .sin_port = htons(9), .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
    vpn->peer_addr = vpn->dtls_addr = (struct sockaddr *)&peer;
    vpn->peer_addrlen = sizeof peer;
    vpn->ip_info.mtu = vpn->cstp_basemtu = MTU;
    vpn->dtls_cipher = strdup("ECDHE-RSA-AES256-GCM-SHA384");
    vpn->dtls12 = 1;
    vpn->dtls_attempt_period = 60;
    vpn->ssl_times.dpd = vpn->dtls_times.dpd = 5;
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, tun));
    for (int i = 0; i < 2; i++) assert(!set_sock_nonblock(tun[i]));
    assert(!openconnect_setup_tun_fd(vpn, tun[0]));
    tls_connect(vpn);
    vpn->dtls_state = DTLS_SLEEPING;
    cmd = openconnect_setup_cmd_pipe(vpn);
    assert(cmd >= 0);
    int ret = openconnect_mainloop(vpn, 300, 10);

    double silent = waiting_since && now - waiting_since > longest ? now - waiting_since : longest;
    int minutes = (int)(seconds / 60) + 1;
    int ok = ret == -EINTR && !twice && silent <= p->longest && hellos >= p->hellos_min &&
             hellos <= p->hellos_max && tls_new <= p->tls_max && asks <= p->asks_per_minute * minutes;
    printf("%s, %d ms: longest wait %d ms (at most %d); %d new UDP connections (%d to %d), %d TLS; %d DPD requests; %d wakeups; %d sent, %d answered, %d twice: %s\n",
           p->name, p->rtt, (int)silent, p->longest, hellos, p->hellos_min, p->hellos_max, tls_new, asks, wakeups,
           sent, answered, twice, ok ? "ok" : "FAILED");
    failures += !ok;

    vpn->peer_addr = vpn->dtls_addr = NULL;
    openconnect_vpninfo_free(vpn);
    close(tun[0]);
    close(tun[1]);
}

int main(void)
{
    static const int rtts[] = { 40, 100, 150, 250 };

    alarm(120);
    setvbuf(stdout, NULL, _IONBF, 0);
    for (size_t r = 0; r < sizeof rtts / sizeof *rtts; r++) {
        int rtt = rtts[r], give_up = 1000 + rtt * 2; /* and then it takes a few round trips */
#define RUN(...) do { struct path p = { .rtt = rtt, __VA_ARGS__ }; run(&p); } while (0)
        /* TLS takes over, and UDP is back soon, without a new TLS connection. */
        RUN(.name = "UDP dies", .kill_udp = 20100, .longest = give_up + rtt,
            .hellos_min = 1, .hellos_max = 1, .asks_per_minute = 20);
        /* The new UDP connection carries the packets. TLS is found dead as late as ever. */
        RUN(.name = "both die", .kill_udp = 20100, .kill_tls = 20100, .longest = give_up + 5 * rtt,
            .hellos_min = 2, .hellos_max = 2, .tls_max = 1, .asks_per_minute = 20);
        RUN(.name = "TLS dies", .kill_tls = 20100, .longest = 7 * rtt + 200,
            .hellos_min = 1, .hellos_max = 1, .tls_max = 1, .asks_per_minute = 20);
        RUN(.name = "UDP is blocked for good", .kill_udp = 20100, .udp_blocked = 20100, .longest = give_up + rtt,
            .hellos_min = 2, .hellos_max = 2, .asks_per_minute = 60);
        RUN(.name = "stall of 0.7 s", .stall_at = 20100, .stall_for = 700, .longest = 1200 + rtt,
            .asks_per_minute = 20);
        /* The old connection goes on as soon as it answers. */
        for (int s = 2; s <= 5; s++)
            RUN(.name = "stall of a few seconds", .stall_at = 20100, .stall_for = s * 1000 - 300,
                .longest = s * 1000 + 300 + rtt, .hellos_min = 1, .hellos_max = 1, .asks_per_minute = 40);
        /* What TLS was given meanwhile must not make it look dead. At 250 ms it does anyway:
         * its last answer before the stall came a second earlier. */
        RUN(.name = "stall of 8 s", .stall_at = 20100, .stall_for = 8000, .longest = 8500 + rtt,
            .hellos_min = 1, .hellos_max = 1 + (rtt == 250), .tls_max = rtt == 250, .asks_per_minute = 60);
        RUN(.name = "round trip jumps to 700 ms", .kill_udp = 20100, .rtt_later = 700, .longest = 1100,
            .asks_per_minute = 20);
        RUN(.name = "one-way stream", .gap = 20, .app = ONE_WAY, .seconds = 300, .longest = 1000000,
            .asks_per_minute = 32);
        /* Asleep: DPD judges the connection, and this doesn't. It would ask 5 times. */
        RUN(.name = "sleeps for 60 s while waiting", .nap_at = 20210, .nap_for = 60000, .seconds = 120,
            .longest = 11000, .hellos_max = 2, .tls_max = 1, .asks_per_minute = 2);
        RUN(.name = "sleeps for 7 s, silent before", .nap_at = 22000, .nap_for = 7000, .pause_at = 20000,
            .pause_for = 2500, .stall_at = 29000, .stall_for = 2500, .longest = 11000, .hellos_max = 2, .tls_max = 1, .asks_per_minute = 2);
        /* Nothing to do with it: as if this didn't exist. */
        RUN(.name = "idle for an hour", .app = IDLE, .seconds = 3600, .longest = 0, .asks_per_minute = 13);
    }
    int rtt = 100;
    RUN(.name = "busy for ten minutes", .gap = 20, .seconds = 600, .longest = rtt + 20, .asks_per_minute = 1);
    /* No more than QUIET_BURST and QUIET_REFILL allow. */
    RUN(.name = "a day of stalls", .stall_at = 20100, .stall_for = 3000, .stall_every = 60000, .gap = 2400,
        .seconds = 86400, .longest = 11000, .hellos_min = 28, .hellos_max = 29, .asks_per_minute = 60);
    for (rtt = 600; rtt <= 2000; rtt += 1400)
        RUN(.name = "UDP dies on a slow link", .kill_udp = 20100, .longest = 13000 + 2 * rtt,
            .hellos_min = 1, .hellos_max = 1, .asks_per_minute = 6);
    /* OpenConnect repeats a DPD request after 2 s, so there are two on their way at times. */
    rtt = 2200;
    RUN(.name = "slow link, idle for a minute", .pause_at = 10000, .pause_for = 60000, .seconds = 120,
        .longest = rtt + 100, .asks_per_minute = 14);
    printf("%d failed\n", failures);
    return failures > 0;
}
