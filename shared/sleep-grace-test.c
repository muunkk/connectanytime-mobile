/* What OpenConnect does with a quiet connection after the device slept, in the real
 * main loop with a clock the test moves: the poll (select, or epoll on Linux) returns
 * at once, having "taken" as long as it asked for, or as long as the device slept. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <arpa/inet.h>
#include <fcntl.h>
#include <openssl/err.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <time.h>

static double awake, slept, set_clock; /* seconds: running, asleep, and the user's changes */
static double began; /* when this run did: days after the last one, unless a test says so */

time_t time(time_t *out)
{
    time_t now = 1000000 + (time_t)(began + awake + slept + set_clock);
    if (out) *out = now;
    return now;
}

int clock_gettime(clockid_t clock, struct timespec *now)
{
    double t = 5000 + began + awake + slept;
#ifdef CLOCK_BOOTTIME
    if (clock == CLOCK_MONOTONIC) t -= slept; /* Linux's stops while asleep */
#endif
    now->tv_sec = (time_t)t;
    now->tv_nsec = (long)((t - (time_t)t) * 1e9);
    return 0;
}

/* The script: from `nap_at` awake seconds, sleep for each of `naps` in turn, `apart`
 * awake seconds after the last. A channel answers a probe `rtt` later, if it's alive. */
static double nap_at, apart, change_at, change;
static const double *naps;
static double rtt;
static int alive[2]; /* TLS, DTLS */
static double answer_at[2], dead_at[2], first_wake;
static int probes[2], dead[2], held[2], probes_asleep[2], idle_loops;
static int known_rtt;           /* ms, measured before the sleep; 0 = never */
static int lose;                /* lose this many probes a channel after waking */
static int connecting;          /* DTLS is, before the sleep; it's up when it answers */
static int dies;                /* the connection is lost during the first sleep */
static const char *address;     /* the connection's local address */
static int measured;            /* the TLS round trip at the end */

#ifdef __linux__
#include <sys/syscall.h>
static int real_getsockname(int fd, struct sockaddr *to, socklen_t *len)
{
    return syscall(SYS_getsockname, fd, to, len);
}
#else
extern int real_getsockname(int, struct sockaddr *, socklen_t *) __asm("___getsockname");
#endif

int getsockname(int fd, struct sockaddr *restrict to, socklen_t *restrict len)
{
    struct sockaddr_in in = { .sin_family = AF_INET, .sin_port = 443 };
    if (!address) return real_getsockname(fd, to, len);
    assert(inet_pton(AF_INET, address, &in.sin_addr) == 1 && *len >= sizeof in);
    memcpy(to, &in, *len = sizeof in);
    return 0;
}

/* The server a replacement connection is opened to, real but for its timing: it says
 * nothing until `server_at` awake seconds after the first wake, or ever if negative. */
static int listener = -1, taken;        /* and whether OpenConnect took the replacement */
static struct openconnect_info *vpn;
static double server_at;
static int opened; /* replacements */
static int accepted, handshakes, refuses, hangs_up /* once */, told;
static SSL_CTX *server_ctx;
static SSL *server;
static struct sockaddr_in server_addr;

static void serve(void)
{
    char data[256];
    if (listener < 0 || server_at < 0 || !first_wake || awake < first_wake + server_at) return;
    int fd = accept(listener, NULL, NULL);
    if (fd >= 0) {
        accepted++;
        fcntl(fd, F_SETFL, O_NONBLOCK);
        if (refuses || hangs_up) {
            hangs_up = 0;
            close(fd);
            return;
        }
        if (server) SSL_free(server);
        server = SSL_new(server_ctx);
        SSL_set_fd(server, fd);
        BIO_set_close(SSL_get_rbio(server), BIO_CLOSE);
    }
    if (!server) return;
    ERR_clear_error();
    if (!SSL_is_init_finished(server)) {
        if (SSL_accept(server) == 1) handshakes++;
    } else if (SSL_read(server, data, sizeof data) > 0) {
        told++; /* the server was sent something, so it could tell whose this is */
    }
    ERR_clear_error();
}

static void *serve_now(void *stop)
{
    while (!*(volatile int *)stop) {
        serve();
        usleep(1000);
    }
    return NULL;
}

static void wait_for(double timeout)
{
    /* While the replacement's handshake is under way, let both ends have their turns. */
    int opening = vpn && vpn->spare_ssl && server_at >= 0 && !handshakes;
    if (opening && awake >= first_wake + server_at) {
        serve();
        usleep(500);
        awake += 0.0001;
        return;
    }
    if (opening && awake + timeout > first_wake + server_at)
        timeout = first_wake + server_at - awake;
    double until = awake + timeout, wake = until;
    for (int i = 0; i < 2; i++)
        if (answer_at[i] && answer_at[i] < wake) wake = answer_at[i];
    if (change && change_at < wake) {
        awake = change_at > awake ? change_at : awake;
        set_clock += change;
        change = 0;
        return;
    }
    if (naps && *naps && nap_at <= wake) {
        awake = nap_at > awake ? nap_at : awake;
        slept += *naps++;
        if (dies) alive[0] = alive[1] = 0;
        nap_at = awake + apart;
        if (!first_wake) {
            first_wake = awake;
            memcpy(probes_asleep, probes, sizeof probes);
        }
        /* Asleep, its timer stands still. App traffic ends the wait on waking. */
        return;
    }
    awake = wake + 0.001;
}

#ifdef HAVE_EPOLL
int epoll_wait(int fd, struct epoll_event *events, int count, int timeout)
#else
int select(int count, fd_set *restrict r, fd_set *restrict w, fd_set *restrict e,
           struct timeval *restrict tv)
#endif
{
#ifndef HAVE_EPOLL
    if (!tv) { /* opening a connection, not waiting in the main loop */
        struct pollfd fds[FD_SETSIZE];
        int n = 0, ready = 0;
        for (int fd = 0; fd < count; fd++) {
            short want = (r && FD_ISSET(fd, r) ? POLLIN : 0) | (w && FD_ISSET(fd, w) ? POLLOUT : 0);
            if (want) fds[n++] = (struct pollfd){ fd, want, 0 };
        }
        poll(fds, n, -1);
        if (r) FD_ZERO(r);
        if (w) FD_ZERO(w);
        for (int i = 0; i < n; i++) {
            if (!fds[i].revents) continue;
            FD_SET(fds[i].fd, fds[i].events & POLLIN ? r : w);
            ready++;
        }
        return ready;
    }
    if (!w) return 0; /* OpenConnect looking for a command, not waiting */
    double timeout = tv->tv_sec * 1000.0 + tv->tv_usec / 1000.0;
    FD_ZERO(r); FD_ZERO(w); FD_ZERO(e);
#endif
    static SSL *last;
    if (vpn && vpn->spare_ssl && vpn->spare_ssl != last) opened++;
    last = vpn ? vpn->spare_ssl : NULL;
    idle_loops++;
    wait_for(timeout / 1000.0);
    return 0;
}

/* What OpenConnect's reconnect does first. */
static void take_replacement(struct openconnect_info *v)
{
    pthread_t thread;
    int stop = 0, before = accepted;
    SSL *spare = v->spare_ssl;
    double was = server_at;
    refuses = server_at = 0;
    assert(!pthread_create(&thread, NULL, serve_now, &stop));
    assert(!openconnect_open_https(v) && v->https_ssl && !v->spare_ssl);
    stop = 1;
    pthread_join(thread, NULL);
    server_at = was;
    taken = spare && v->https_ssl == spare && accepted == before + (before == 0);
    openconnect_close_https(v, 0);
}

static double stop_at;
static int channel(struct openconnect_info *v, struct keepalive_info *ka, int i, int *timeout)
{
    if (answer_at[i] && awake >= answer_at[i]) {
        answer_at[i] = 0;
        ka->last_rx = time(NULL);
        ka_answered(ka);
        if (i) v->dtls_state = DTLS_CONNECTED;
    }
    if (ka_holding(ka)) held[i]++;
    switch (keepalive_action(ka, timeout)) {
    case KA_DPD:
        probes[i]++;
        if (first_wake && probes[i] - probes_asleep[i] <= lose) return 1;
        if (alive[i] && !answer_at[i]) answer_at[i] = awake + rtt;
        return 1;
    case KA_DPD_DEAD:
        if (!dead[i]++) dead_at[i] = awake;
        if (!i && listener >= 0) take_replacement(v);
        ka->last_rx = time(NULL); /* a new connection */
        alive[i] = 1;
        return 1;
    }
    if (awake >= stop_at) v->quit_reason = "done";
    else if (*timeout > (stop_at - awake) * 1000) *timeout = (int)((stop_at - awake) * 1000) + 1;
    return 0;
}
static int tls(struct openconnect_info *v, int *timeout, int readable)
{
    return channel(v, &v->ssl_times, 0, timeout);
}
static int dtls(struct openconnect_info *v, int *timeout, int readable)
{
    return channel(v, &v->dtls_times, 1, timeout);
}
static void quiet(void *ctx, int level, const char *fmt, ...) {}
static int trust(void *ctx, const char *reason) { return 0; }

/* Replacements the server never got to see hold a TLS greeting at most. */
static void said_nothing(void)
{
    unsigned char data[4096];
    int fd;
    while (listener >= 0 && (fd = accept(listener, NULL, NULL)) >= 0) {
        ssize_t got = recv(fd, data, sizeof data, MSG_DONTWAIT);
        assert(got <= 0 || (data[0] == 22 && got < 3000));
        close(fd);
    }
}

/* The connection from before the sleep, which leaves OpenConnect its TLS settings. */
static void first_https(struct openconnect_info *v)
{
    pthread_t thread;
    int stop = 0;
    double was = server_at;
    int no = refuses, once = hangs_up;
    refuses = hangs_up = 0;
    server_at = 0;
    first_wake = 1;
    awake = 1;
    assert(!pthread_create(&thread, NULL, serve_now, &stop));
    assert(!openconnect_open_https(v));
    stop = 1;
    pthread_join(thread, NULL);
    openconnect_close_https(v, 0);
    SSL_free(server);
    server = NULL;
    server_at = was;
    refuses = no;
    hangs_up = once;
    first_wake = awake = 0;
}

static void listen_for_replacements(void)
{
    socklen_t len = sizeof server_addr;
    EVP_PKEY *key = EVP_RSA_gen(2048);
    X509 *cert = X509_new();
    X509_gmtime_adj(X509_getm_notBefore(cert), -60);
    X509_gmtime_adj(X509_getm_notAfter(cert), 86400 * 365);
    X509_set_pubkey(cert, key);
    assert(X509_sign(cert, key, EVP_sha256()));
    server_ctx = SSL_CTX_new(TLS_server_method());
    assert(SSL_CTX_use_certificate(server_ctx, cert) == 1 && SSL_CTX_use_PrivateKey(server_ctx, key) == 1);
    X509_free(cert);
    EVP_PKEY_free(key);
    server_addr.sin_family = AF_INET;
    server_addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    listener = socket(AF_INET, SOCK_STREAM, 0);
    assert(!bind(listener, (void *)&server_addr, sizeof server_addr) && !listen(listener, 8));
    address = NULL;
    assert(!real_getsockname(listener, (void *)&server_addr, &len));
    fcntl(listener, F_SETFL, O_NONBLOCK);
}

static double later = 200000;
static void run(int dpd, double how_long)
{
    static const struct vpn_proto proto = { .name = "test", .tcp_mainloop = tls, .udp_mainloop = dtls };
    struct openconnect_info *v = openconnect_vpninfo_new(NULL, trust, NULL, NULL, quiet, NULL);
    int fds[2];
    assert(v && !pipe(fds));
    vpn = v;
    v->proto = &proto;
    v->dtls_state = connecting ? DTLS_CONNECTING : DTLS_CONNECTED;
    assert(!openconnect_setup_tun_fd(v, fds[0]) && openconnect_setup_cmd_pipe(v) >= 0);
    began += awake + slept + later;
    awake = slept = set_clock = first_wake = 0;
    memset(answer_at, 0, sizeof answer_at);
    memset(dead_at, 0, sizeof dead_at);
    memset(probes, 0, sizeof probes);
    memset(dead, 0, sizeof dead);
    memset(held, 0, sizeof held);
    idle_loops = 0;
    v->ssl_times.dpd = v->dtls_times.dpd = dpd;
    v->ssl_times.last_rx = v->dtls_times.last_rx = time(NULL);
    v->ssl_times.rtt = v->dtls_times.rtt = known_rtt;
    if (address) v->ssl_fd = fds[0];
    accepted = handshakes = taken = told = opened = 0;
    if (listener >= 0) {
        v->hostname = strdup("127.0.0.1");
        v->port = ntohs(server_addr.sin_port);
        v->peer_addr = malloc(v->peer_addrlen = sizeof server_addr);
        memcpy(v->peer_addr, &server_addr, sizeof server_addr);
        assert(!openconnect_init_ssl());
        first_https(v);
        accepted = handshakes = 0;
    }
    stop_at = how_long;
    openconnect_mainloop(v, 60, 10);
    measured = v->ssl_times.rtt;
    assert(!v->spare_ssl); /* never left open */
    v->ssl_fd = -1;
    vpn = NULL;
    openconnect_vpninfo_free(v);
    said_nothing();
    close(fds[0]);
    close(fds[1]);
    assert(idle_loops < 2000);
}

static void script(int tls_alive, int dtls_alive, double answer, const double *sleeps, double gap)
{
    alive[0] = tls_alive;
    alive[1] = dtls_alive;
    rtt = answer;
    naps = sleeps;
    nap_at = 1.5;
    apart = gap;
    change = 0;
    known_rtt = 40;
    lose = dies = connecting = refuses = hangs_up = 0;
    server_at = 0;
    address = NULL;
}

/* OpenConnect's own DTLS receive, over a TLS connection in memory. */
static void padded_answers(void)
{
    struct openconnect_info *v = openconnect_vpninfo_new(NULL, trust, NULL, NULL, quiet, NULL);
    char answer[200] = { AC_PKT_DPD_RESP };
    int fds[2], timeout = INT_MAX;
    BIO *a, *b;
    listen_for_replacements(); /* for its certificate */
    SSL_CTX *ctx = SSL_CTX_new(TLS_client_method());
    SSL *client = SSL_new(ctx), *peer = SSL_new(server_ctx);
    assert(v && !pipe(fds) && BIO_new_bio_pair(&a, 0, &b, 0) == 1);
    SSL_set_bio(client, a, a);
    SSL_set_bio(peer, b, b);
    SSL_set_connect_state(client);
    SSL_set_accept_state(peer);
    for (int i = 0; i < 10; i++) {
        SSL_do_handshake(client);
        SSL_do_handshake(peer);
    }
    assert(SSL_is_init_finished(client) && SSL_is_init_finished(peer));
    v->dtls_ssl = client;
    v->dtls_fd = fds[0];
    v->dtls_state = DTLS_CONNECTED;
    v->ip_info.mtu = 1400;
    v->dtls_times.asked = ka_clock() - 50;
    assert(SSL_write(peer, answer, sizeof answer) == sizeof answer);
    dtls_mainloop(v, &timeout, 1);
    assert(!v->dtls_times.rtt && v->dtls_times.last_rx == time(NULL));
    assert(SSL_write(peer, answer, 1) == 1);
    dtls_mainloop(v, &timeout, 1);
    assert(v->dtls_times.rtt == 51);
    v->dtls_ssl = NULL;
    v->dtls_fd = -1;
    v->dtls_state = DTLS_DISABLED;
    openconnect_vpninfo_free(v);
    SSL_free(client);
    SSL_free(peer);
    SSL_CTX_free(ctx);
    close(fds[0]);
    close(fds[1]);
}

int main(void)
{
    static const double lengths[] = { 6, 9, 10, 11, 12, 30, 60, 300, 28800 };
    double nap[2] = { 0 }, many[101] = { 0 }, before[2];

    /* A connection that outlived the sleep is kept, whatever the sleep's length. */
    for (size_t i = 0; i < sizeof lengths / sizeof *lengths; i++) {
        nap[0] = lengths[i];
        for (int slow = 0; slow < 2; slow++) {
            script(1, 1, slow ? 0.2 : 0.04, nap, 0);
            known_rtt = slow ? 200 : 40;
            run(5, 40);
            assert(!dead[0] && !dead[1]);
        }
        /* One that didn't is given up within 0.3 s, or when it would have been anyway.
         * (time() counts whole seconds, hence up to one more.) A link too slow to answer
         * in that time, or of unknown speed, isn't asked: that costs what it did before. */
        static const struct { int rtt; double most; } links[] = {
            { 40, 0.3 }, { 200, 0.3 }, { 201, 0 }, { 2000, 0 }, { 0, 0 }
        };
        for (size_t l = 0; l < sizeof links / sizeof *links; l++) {
            script(0, 0, 0, nap, 0);
            known_rtt = links[l].rtt;
            run(5, 40);
            double anyway = 11 - lengths[i] - first_wake + 1, limit = links[l].most;
            if (!limit) anyway++; /* as before, it may only look when a probe is due */
            if (anyway > limit) limit = anyway;
            for (int c = 0; c < 2; c++) {
                assert(dead[c] == 1 && dead_at[c] - first_wake <= limit + 0.02);
                assert(probes[c] <= 12);
                if (lengths[i] > 10) /* and packets wait meanwhile */
                    assert(links[l].most ? held[c] : !held[c] && dead_at[c] - first_wake < 0.01);
            }
        }
    }
    puts("ok   a live connection outlasts a sleep; a dead one costs 0.3 s at most, and none on a slow link");

    /* A lost probe or two doesn't cost the connection. */
    nap[0] = 60;
    script(1, 1, 0.04, nap, 0);
    lose = 2;
    run(5, 40);
    assert(!dead[0] && !dead[1]);
    puts("ok   lost probes are repeated in time");

    /* The round trip comes from the probes sent while awake: too long, so don't ask. */
    script(1, 1, 0.3, nap, 0);
    known_rtt = 0;
    nap_at = 8;
    run(5, 40);
    assert(dead[0] == 1 && dead_at[0] - first_wake < 0.01 && !held[0]);
    script(1, 1, 0.1, nap, 0);
    known_rtt = 0;
    nap_at = 8;
    run(5, 40);
    assert(!dead[0] && !dead[1]);
    script(1, 1, 0.3, NULL, 0);
    run(5, 8);
    assert(measured >= 300 && measured <= 305);
    /* One slow answer doesn't change that. After two, the link is slow. */
    for (int slow = 1; slow < 3; slow++) {
        script(1, 1, 0.3, nap, 0);
        nap_at = slow * 5.6 + 1;
        run(5, 40);
        assert(probes_asleep[0] == slow && dead[0] == (slow == 2));
        if (slow == 2) assert(dead_at[0] - first_wake < 0.01);
    }
    /* An answer after the probe was repeated isn't measured: which one does it answer? */
    script(1, 1, 0.25, nap, 0);
    run(5, 4);
    assert(!dead[0] && measured == 40);
    /* A fast link that turned slow while asleep costs no more than the others. */
    script(1, 1, 2, nap, 0);
    run(5, 20);
    assert(dead[0] == 1 && dead_at[0] - first_wake < 0.32);
    /* An answer that comes after giving up isn't a round trip. */
    struct keepalive_info late = { .dpd = 5, .last_rx = time(NULL) - 60 };
    int timeout = INT_MAX;
    late.asked = ka_clock() - 5000;
    assert(keepalive_action(&late, &timeout) == KA_DPD_DEAD);
    ka_answered(&late);
    assert(!late.rtt);
    puts("ok   one slow answer doesn't stop the check; a slow link does, and costs no more");

    /* No wait if the address the connection is from is gone. */
    for (int gone = 0; gone < 2; gone++) {
        script(1, 1, 0.04, nap, 0);
        address = gone ? "192.0.2.1" : "127.0.0.1";
        run(5, 40);
        assert(dead[0] == gone && dead[1] == gone);
        if (gone) assert(dead_at[0] - first_wake < 0.01 && !held[0] && !held[1]);
    }
    puts("ok   no wait for a connection from an address this device no longer has");

    /* Each channel on its own. */
    script(1, 0, 0.04, nap, 0);
    run(5, 30);
    assert(!dead[0] && dead[1] == 1);
    script(0, 1, 0.04, nap, 0);
    run(5, 30);
    assert(dead[0] == 1 && !dead[1]);
    /* DTLS, silent for the DPD interval on waking, is dropped as soon as probes fail: TLS
     * carries on without it. TLS keeps the server's limit, and so does a shorter silence. */
    for (int c = 0; c < 2; c++) {
        nap[0] = 6;
        script(c == 1, c == 0, 0.04, nap, 0);
            run(5, 30);
        assert(dead[c] == 1 && !dead[!c]);
        assert(c ? dead_at[c] - first_wake < 0.32 && held[c] : dead_at[c] - first_wake > 2.9);
    }
    nap[0] = 3;
    script(1, 0, 0.04, nap, 0);
    run(5, 30);
    assert(!dead[0] && dead[1] == 1 && dead_at[1] - first_wake > 5);
    puts("ok   TLS and DTLS are judged separately");

    /* Short wakes can't add up: one grace period per silence, not per sleep. */
    for (int i = 0; i < 100; i++) many[i] = 12;
    script(0, 0, 0, many, 1);
    run(5, 200);
    assert(dead[0] == 1 && dead_at[0] - first_wake <= 0.32);
    script(1, 1, 0.04, many, 1);
    run(5, 200);
    assert(!dead[0] && !dead[1] && probes[0] <= 150 && probes[1] <= 150);
    puts("ok   100 short wakes: one grace period, no reconnect, no flood of probes");

    /* Awake, nothing changes: these are the times without the patch. */
    static const int intervals[] = { 2, 5, 30 }, given_up[] = { 5, 11, 75 };
    for (int i = 0; i < 3; i++) {
        script(0, 0, 0, NULL, 0);
        run(intervals[i], 3 * intervals[i]);
        assert(dead[0] == 1 && dead[1] == 1 && (int)dead_at[0] == given_up[i] && probes[0] <= 3);
    }
    /* Nor when the time is set while awake, either way. */
    for (int i = 0; i < 2; i++) {
        script(0, 0, 0, NULL, 0);
        change_at = 1;
        change = i ? 3600 : -3600;
        run(5, 30);
        before[i] = dead[0] ? dead_at[0] : -1;
    }
    assert(before[0] == -1);                   /* back: silence isn't noticed, as before */
    assert(before[1] >= 0 && before[1] < 1.1); /* forward: given up at once, as before */
    puts("ok   awake, the timing is the server's, also when the clock is set");

    /* No interval from the server: never probed, never given up. */
    nap[0] = 300;
    script(0, 0, 0, nap, 0);
    run(0, 60);
    assert(!probes[0] && !probes[1] && !dead[0] && !dead[1]);
    puts("ok   dead-peer detection stays off if the server turned it off");

    padded_answers();
    puts("ok   the answer to an MTU probe doesn't count as a round trip");

    /* From here on, a replacement can be opened while the connection is checked. */
    signal(SIGPIPE, SIG_IGN);
    nap[0] = 60;
    /* Dead: once a round trip and 0.1 s pass, one is opened, and used as soon as it's up. */
    script(0, 0, 0, nap, 0);
    server_at = 0.3;
    run(5, 20);
    assert(dead[0] == 1 && dead_at[0] - first_wake >= 0.3 && dead_at[0] - first_wake < 0.4);
    assert(accepted == 1 && taken && !told && held[0]);
    script(0, 0, 0, nap, 0);
    run(5, 20);
    assert(dead[0] == 1 && dead_at[0] - first_wake >= 0.14 && dead_at[0] - first_wake < 0.25 && taken);
    /* Alive: the answer comes first, so none is opened. */
    script(1, 1, 0.04, nap, 0);
    run(5, 20);
    assert(!dead[0] && !dead[1] && !accepted && !opened);
    /* A slow answer: kept, and the replacement is closed having said nothing. */
    script(1, 1, 0.25, nap, 0);
    server_at = 0.3;
    run(5, 20);
    assert(!dead[0] && !dead[1] && opened == 1 && !handshakes && !told);
    puts("ok   a dead connection's replacement is used once it's up; a live one needs none");

    /* It isn't up, so giving up sooner would gain nothing: a slow answer still counts. */
    script(1, 0, 1.5, nap, 0);
    server_at = -1;
    run(5, 20);
    assert(!dead[0]);
    script(0, 0, 0, nap, 0);
    server_at = -1;
    run(5, 20);
    assert(dead[0] == 1 && dead_at[0] - first_wake > 2.9 && dead_at[0] - first_wake < 3.02 && taken);
    puts("ok   until it is up, a slow answer still counts, for up to 3 s");

    /* DTLS answers: it carries the packets, so TLS gets its full time. */
    script(0, 1, 0.04, nap, 0);
    run(5, 20);
    assert(!dead[1] && dead[0] == 1 && dead_at[0] - first_wake > 2.9 && !opened);
    /* But one that opens only now says nothing about the old connection. */
    script(0, 1, 0.04, nap, 0);
    connecting = 1;
    run(5, 20);
    assert(dead[0] == 1 && dead_at[0] - first_wake < 0.25 && taken);
    puts("ok   no hurry while DTLS answers");

    /* It fails: nothing to wait for, so a fresh connection at once. */
    script(0, 0, 0, nap, 0);
    server_at = 0.01;
    refuses = 1;
    run(5, 2);
    assert(dead[0] == 1 && dead_at[0] - first_wake > 0.14 && dead_at[0] - first_wake < 0.2 && !taken);
    /* ...or the server closes it just before it's needed. */
    script(0, 0, 0, nap, 0);
    server_at = -1;
    hangs_up = 1;
    run(5, 20);
    assert(dead[0] == 1);
    assert(!taken && accepted == 2);
    puts("ok   a replacement that fails doesn't stand in the way of another");

    /* The device sleeps again with one open: that may be as dead by then, so it's dropped. */
    static const double twice[] = { 60, 60, 0 };
    script(0, 0, 0, twice, 0.3);
    server_at = 0.35; /* so its handshake is under way */
    run(5, 20);
    assert(opened == 1 && dead[0] == 1 && dead_at[0] - first_wake < 0.4 && !taken && accepted == 2);
    puts("ok   a replacement that slept isn't used");

    /* Servers can block an address that leaves connections unfinished: at most three are
     * left unused, however many naps and sessions, and none after that for a day. Ones that
     * are used don't count. Without one, there are 0.3 s to answer. */
    static const struct { double hours; int unused, opens; } steps[] = {
        { 100, 0, 1 }, { 0.01, 0, 1 }, { 0.01, 0, 1 }, { 0.01, 0, 1 }, { 0.01, 0, 1 },
        { 0.01, 1, 1 }, { 12, 1, 1 }, { 0.01, 0, 1 }, { 20, 1, 1 },
        { 0.01, 1, 0 }, { 0.01, 0, 0 }, { 12, 1, 0 }, { 11.5, 0, 0 },
        { 2, 0, 1 }, { 0.01, 1, 1 }, { 0.01, 1, 1 }, { 0.01, 1, 1 }, { 0.01, 0, 0 },
    };
    for (size_t i = 0; i < sizeof steps / sizeof *steps; i++) {
        later = steps[i].hours * 3600;
        script(steps[i].unused, steps[i].unused, 0.25, nap, 0);
            server_at = steps[i].unused ? 0.3 : 0;
        run(5, 20);
        assert(opened == steps[i].opens && dead[0] == !steps[i].unused);
        assert(taken == (steps[i].opens && !steps[i].unused));
        if (!steps[i].unused && !steps[i].opens)
            assert(dead_at[0] - first_wake > 0.29 && dead_at[0] - first_wake < 0.32);
    }
    puts("ok   at most three replacements are left unused, then none for a day");
    return 0;
}
