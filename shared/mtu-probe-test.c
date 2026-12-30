/* The search for the largest packet DTLS can carry, in OpenConnect's own main loop. An app
 * keeps sending and receiving meanwhile: nothing may wait for the search or get lost to it,
 * and it has to end at the right size however slow or lossy the path is. Only the TLS and
 * DTLS record calls, the poll and the clock are replaced: time passes when the poll waits,
 * so this takes no real time and always goes the same way. No network. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <poll.h>
#include <time.h>
#include <openssl/ssl.h>

enum { NEGOTIATED = 1294, TICK = 20, MAX_FLYING = 4096, MAX_PACKETS = 20000 };
enum answer { SAME_SIZE, ONE_BYTE, NOTHING };

struct path {
    const char *name;
    int rtt, fits;          /* largest packet DTLS gets through, either way */
    int loss;               /* percent each way, DTLS only */
    double out_at, out_for; /* DTLS gets nothing through for a while */
    enum answer answer;
    int late;               /* every answer comes again, this much later */
    int bigger_later;       /* larger answers take longer: up to this much */
    int ip6, rekey_at, seconds;
    int want;               /* MTU at the end */
    char stop;              /* a command to send during the search */
};

static const struct path *path;
static struct openconnect_info *vpn;
static struct vpn_proto proto;
static struct { double at; int len; unsigned char type, seq[4]; } flying[MAX_FLYING];
static int nflying, tun[2], cmd, ssl_error, failures;
static double now, end, next_tick;
static unsigned seed;
static int settled;

static int sent_up, sent_down, probes, probe_bytes, last_probe_ms;
static unsigned char up[MAX_PACKETS], down[MAX_PACKETS];
static double last_up, last_down, gap_up, gap_down, udp_since, ended;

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

static int lost(int len, double at)
{
    seed = seed * 1103515245 + 12345;
    return len > path->fits || (int)((seed >> 16) % 100) < path->loss ||
        (at >= path->out_at && at < path->out_at + path->out_for);
}

static void fly(double at, int len, unsigned char type, const void *seq)
{
    assert(nflying < MAX_FLYING);
    flying[nflying].at = at;
    flying[nflying].len = len;
    flying[nflying].type = type;
    memcpy(flying[nflying++].seq, seq, 4);
}

static int next_flying(void)
{
    int next = -1;
    for (int i = 0; i < nflying; i++)
        if (next < 0 || flying[i].at < flying[next].at) next = i;
    return next;
}

/* An IP packet with its number in it */
static void make(unsigned char *p, int len, const void *seq)
{
    memset(p, 0, len);
    p[0] = 0x45;
    store_be16(p + 2, len);
    memcpy(p + 20, seq, 4);
}

static void count(const unsigned char *p, int len, unsigned char *seen, double *last, double *gap, double at)
{
    int seq;
    memcpy(&seq, p + 20, 4);
    assert(len >= 24 && seq >= 0 && seq < MAX_PACKETS);
    if (load_be16(p + 2) != len) return; /* cut short, so useless */
    seen[seq]++;
    if (at - *last > *gap) *gap = at - *last;
    if (at > *last) *last = at;
}

int SSL_get_error(const SSL *ssl, int ret)
{
    return ssl_error;
}

int SSL_write(SSL *ssl, const void *buf, int size)
{
    const unsigned char *p = buf;
    double there = now + path->rtt / 2.0, back = now + path->rtt;

    if (ssl != vpn->dtls_ssl) {
        if (p[6] == AC_PKT_DATA) count(p + 8, size - 8, up, &last_up, &gap_up, there);
        return size;
    }
    int len = size - 1;
    if (p[0] == AC_PKT_DATA) {
        if (!udp_since) udp_since = now;
        if (!lost(len, now)) count(p + 1, len, up, &last_up, &gap_up, there);
    } else if (p[0] == AC_PKT_DPD_OUT) {
        if (len) {
            probes++;
            probe_bytes += len;
            last_probe_ms = (int)now;
        }
        if (lost(len, now) || path->answer == NOTHING) return size;
        if (path->answer == ONE_BYTE) len = 0;
        if (!lost(len, now)) {
            back += len * path->bigger_later / NEGOTIATED;
            fly(back, len, AC_PKT_DPD_RESP, "\0\0\0");
            if (path->late) fly(back + path->late, len, AC_PKT_DPD_RESP, "\0\0\0");
        }
    }
    return size;
}

int SSL_read(SSL *ssl, void *buf, int size)
{
    int i = ssl == vpn->dtls_ssl ? next_flying() : -1;
    if (i < 0 || flying[i].at > now) {
        ssl_error = SSL_ERROR_WANT_READ;
        return -1;
    }
    unsigned char p[NEGOTIATED + 1];
    make(p + 1, flying[i].len > 24 ? flying[i].len : 24, flying[i].seq);
    p[0] = flying[i].type;
    int len = flying[i].len + 1 < size ? flying[i].len + 1 : size; /* a small buffer cuts it */
    memcpy(buf, p, len);
    flying[i] = flying[--nflying];
    return len;
}

/* The app sends a small and a full-size packet at a time, no larger than the detected MTU:
 * what happens to larger ones once it's known isn't the search's business. The server
 * sends small ones over DTLS. */
static void tick(void)
{
    int sizes[] = { 100, vpn->ip_info.mtu };
    for (int i = 0; i < 2; i++) {
        unsigned char p[4 + NEGOTIATED] = { 0, 0, 0, AF_INET };
        make(p + 4, sizes[i], &sent_up);
        assert(write(tun[1], p, sizes[i] + 4) == sizes[i] + 4);
        sent_up++;
    }
    if (!lost(100, now)) fly(now + path->rtt / 2.0, 100, AC_PKT_DATA, &sent_down);
    else down[sent_down] = 1;
    sent_down++;
}

static int readable(int fd)
{
    struct pollfd p = { .fd = fd, .events = POLLIN };
    return poll(&p, 1, 0) == 1;
}

int select(int nfds, fd_set *restrict r, fd_set *restrict w, fd_set *restrict e, struct timeval *restrict tv)
{
    double until = tv ? now + tv->tv_sec * 1000.0 + tv->tv_usec / 1000.0 : 1e12;
    fd_set want = *r;
    int fds[] = { tun[0], vpn->cmd_fd, vpn->dtls_fd }, ready = 0;

    FD_ZERO(r);
    if (!tv || tv->tv_sec || tv->tv_usec) {
        if (w) FD_ZERO(w);
        if (e) FD_ZERO(e);
    }
    for (;;) {
        unsigned char b[4 + NEGOTIATED];
        ssize_t n;
        while ((n = read(tun[1], b, sizeof b)) > 0)
            count(b + 4, (int)n - 4, down, &last_down, &gap_down, now);
        while (now >= next_tick && next_tick < end - 2 * path->rtt - 200) {
            tick();
            next_tick += TICK;
        }
        /* Once DTLS carries the app's packets, a second more is enough. */
        if (!settled && udp_since && !path->stop && now > udp_since + 1000) {
            settled = 1;
            end = now + 2 * path->rtt + 200;
        }
        if (now >= end && !ended) {
            ended = now;
            assert(write(cmd, path->stop ? &path->stop : "x", 1) == 1);
        }
        int i = next_flying();
        for (int j = 0; j < 3; j++)
            if (FD_ISSET(fds[j], &want) && (j < 2 ? readable(fds[j]) : i >= 0 && flying[i].at <= now)) {
                FD_SET(fds[j], r);
                ready++;
            }
        if (ready || now >= until) return ready;
        double next = until;
        if (i >= 0 && flying[i].at > now && flying[i].at < next) next = flying[i].at;
        if (next_tick > now && next_tick < next) next = next_tick;
        if (end > now && end < next) next = end;
        if (path->rekey_at > now && path->rekey_at < next) next = path->rekey_at;
        now = next;
        if (path->rekey_at && now == path->rekey_at) dtls_detect_mtu(vpn);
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

static void run(const struct path *p, unsigned with_seed)
{
    static struct sockaddr_in peer = { .sin_family = AF_INET };
    path = p;
    seed = with_seed;
    nflying = settled = sent_up = sent_down = probes = probe_bytes = last_probe_ms = 0;
    now = next_tick = last_up = last_down = gap_up = gap_down = udp_since = ended = 0;
    end = p->stop ? 150 : p->seconds * 1000.0;
    memset(up, 0, sizeof up);
    memset(down, 0, sizeof down);

    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    proto = *vpn->proto;
    proto.vpn_close_session = NULL;
    vpn->proto = &proto;
    vpn->peer_addr = (struct sockaddr *)&peer;
    vpn->ip_info.mtu = NEGOTIATED;
    vpn->ip_info.addr6 = p->ip6 ? "fd00::2" : NULL;
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, tun));
    int size = 1 << 21;
    for (int i = 0; i < 2; i++) {
        assert(!setsockopt(tun[i], SOL_SOCKET, SO_SNDBUF, &size, sizeof size));
        assert(!setsockopt(tun[i], SOL_SOCKET, SO_RCVBUF, &size, sizeof size));
        assert(!set_sock_nonblock(tun[i]));
    }
    assert(!openconnect_setup_tun_fd(vpn, tun[0]));
    vpn->https_ssl = new_ssl();
    vpn->ssl_fd = socket(AF_INET, SOCK_DGRAM, 0);
    monitor_fd_new(vpn, ssl);
    vpn->dtls_ssl = new_ssl();
    vpn->dtls_fd = socket(AF_INET, SOCK_DGRAM, 0);
    monitor_fd_new(vpn, dtls);
    monitor_read_fd(vpn, dtls);
    vpn->dtls_state = DTLS_CONNECTED;
    cmd = openconnect_setup_cmd_pipe(vpn);
    assert(cmd >= 0);

    /* As when the DTLS handshake completes */
    dtls_detect_mtu(vpn);
    int ret = openconnect_mainloop(vpn, 0, 0);

    int missing = 0, twice = 0, big = path->want, ok = 1;
    for (int i = 0; i < sent_up; i++) { missing += !up[i]; twice += up[i] > 1; }
    int missing_down = 0;
    for (int i = 0; i < sent_down; i++) missing_down += down[i] != 1;
    if (p->stop) {
        ok = ret == (p->stop == OC_CMD_CANCEL ? -EINTR : p->stop == OC_CMD_DETACH ? -ECONNABORTED : 0) &&
             now == ended;
    } else {
        /* A lost packet is its own gap. The first one takes half a round trip. */
        int longest = (int)(gap_up > gap_down ? gap_up : gap_down);
        ok = vpn->ip_info.mtu == big && !twice &&
             longest <= TICK * (p->loss ? 5 : 1) + p->rtt / 2 + 1 + (int)p->out_for;
        /* When the MTU drops, OpenConnect cuts what the app had already handed over. */
        if (!p->loss && !p->out_for) ok = ok && missing <= (big < NEGOTIATED) && !missing_down;
        if (p->answer != SAME_SIZE)
            ok = ok && !udp_since && probes < 60 && last_probe_ms > end / 2; /* still trying, slowly */
        else if (p->fits < (p->ip6 ? 1280 : 576))
            ok = ok && !udp_since && probes < 260;
        else
            /* At most 11 sizes, each ruled out by five answers sent over 200 ms */
            ok = ok && udp_since && udp_since <= 2300 + 13 * p->rtt + 2 * p->out_for && probes < 260;
    }
    if (!ok || !with_seed) {
        printf("%s, %d ms: ", p->name, p->rtt);
        if (p->stop) printf("ended after %d ms, returned %d", (int)(now - ended), ret);
        else printf("silent %d ms up, %d down; MTU %d (want %d); DTLS used from %d ms; %d probes; %d up and %d down lost",
                    (int)gap_up, (int)gap_down, vpn->ip_info.mtu, big, (int)udp_since, probes, missing, missing_down);
        printf(": %s\n", ok ? "ok" : "FAILED");
    }
    failures += !ok;

    vpn->peer_addr = NULL;
    vpn->ip_info.addr6 = NULL;
    openconnect_vpninfo_free(vpn);
    close(tun[0]);
    close(tun[1]);
}

int main(void)
{
    static const int rtts[] = { 20, 150, 300, 340, 400, 600, 1000, 2000 };
    static const int sizes[] = { NEGOTIATED, NEGOTIATED - 1, 1228, 1134, 577, 576 };
    static const char stops[] = { OC_CMD_CANCEL, OC_CMD_DETACH, OC_CMD_PAUSE };

    alarm(60);
    setvbuf(stdout, NULL, _IONBF, 0);
    for (size_t r = 0; r < sizeof rtts / sizeof *rtts; r++) {
        int rtt = rtts[r];
        struct path p = { .rtt = rtt, .seconds = 12 + rtt / 50 };
        for (size_t i = 0; i < sizeof sizes / sizeof *sizes; i++) {
            char name[40];
            snprintf(name, sizeof name, "path carries %d", sizes[i]);
            p.name = name;
            p.fits = p.want = sizes[i];
            run(&p, 0);
        }

        p.fits = 1134;
        p.want = 1134;
        p.name = "answers repeated 700 ms later";
        p.late = 700;
        run(&p, 0);
        p.late = 0;
        p.name = "larger answers up to 100 ms slower";
        p.bigger_later = 100;
        run(&p, 0);
        p.bigger_later = 0;
        p.name = "new handshake during the search";
        p.rekey_at = rtt * 3 / 2 + 30;
        run(&p, 0);
        p.rekey_at = 0;
        p.name = "IPv6 inside";
        p.ip6 = 1;
        p.fits = p.want = 1285;
        run(&p, 0);
        p.ip6 = 0;

        /* Dropouts: at the start, and during a search for a smaller size */
        for (int small = 0; small < 2; small++) {
            p.fits = p.want = small ? 1134 : NEGOTIATED;
            p.out_for = 1000;
            p.name = small ? "1 s dropout at the start, path carries 1134" : "1 s dropout at the start";
            run(&p, 0);
            p.out_at = rtt * 2 + 100;
            p.name = small ? "1 s dropout later, path carries 1134" : "1 s dropout later";
            run(&p, 0);
            p.out_at = 0;
            p.out_for = 0;
        }

        /* If DTLS can't be shown to carry anything, TLS has to. */
        p.want = NEGOTIATED;
        p.name = "path carries less than the minimum";
        p.fits = 500;
        run(&p, 0);
        p.name = "path carries less than the IPv6 minimum";
        p.fits = 1200;
        p.ip6 = 1;
        run(&p, 0);
        p.ip6 = 0;
        p.name = "server doesn't pad its answers";
        p.fits = NEGOTIATED;
        p.answer = ONE_BYTE;
        run(&p, 0);
        p.name = "no answers";
        p.answer = NOTHING;
        run(&p, 0);
        p.answer = SAME_SIZE;

        for (int i = 0; i < 3; i++) {
            static const char *const names[] = { "cancel", "detach", "pause" };
            p.name = names[i];
            p.stop = stops[i];
            p.fits = 1134;
            run(&p, 0);
        }
        p.stop = 0;

        int before = failures, runs = 0;
        for (int small = 0; small < 2; small++)
            for (unsigned s = 1; s <= 20; s++, runs++) {
                p.name = small ? "3% loss, path carries 1134" : "3% loss";
                p.fits = p.want = small ? 1134 : NEGOTIATED;
                p.loss = 3;
                run(&p, s * 7919);
            }
        printf("3%% loss each way, %d ms: %d of %d ok\n", rtt, runs - failures + before, runs);
    }
    printf("%d failed\n", failures);
    return failures > 0;
}
