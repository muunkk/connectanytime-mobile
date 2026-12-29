/* What OpenConnect does with a quiet connection after the device slept, in the real
 * main loop with a clock the test moves: the poll (select, or epoll on Linux) returns
 * at once, having "taken" as long as it asked for, or as long as the device slept. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <time.h>

static double awake, slept, set_clock; /* seconds: running, asleep, and the user's changes */

time_t time(time_t *out)
{
    time_t now = 1000000 + (time_t)(awake + slept + set_clock);
    if (out) *out = now;
    return now;
}

int clock_gettime(clockid_t clock, struct timespec *now)
{
    double t = 5000 + awake + slept;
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
static int probes[2], dead[2], idle_loops;

static void wait_for(double timeout)
{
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
        nap_at = awake + apart;
        if (!first_wake) first_wake = awake;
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
    if (!w) return 0; /* OpenConnect looking for a command, not waiting */
    double timeout = tv->tv_sec * 1000.0 + tv->tv_usec / 1000.0;
    FD_ZERO(r); FD_ZERO(w); FD_ZERO(e);
#endif
    idle_loops++;
    wait_for(timeout / 1000.0);
    return 0;
}

static double stop_at;
static int channel(struct openconnect_info *v, struct keepalive_info *ka, int i, int *timeout)
{
    if (answer_at[i] && awake >= answer_at[i]) {
        answer_at[i] = 0;
        ka->last_rx = time(NULL);
    }
    switch (keepalive_action(ka, timeout)) {
    case KA_DPD:
        probes[i]++;
        if (alive[i] && !answer_at[i]) answer_at[i] = awake + rtt;
        return 1;
    case KA_DPD_DEAD:
        if (!dead[i]++) dead_at[i] = awake;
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

static void run(int dpd, double how_long)
{
    static const struct vpn_proto proto = { .name = "test", .tcp_mainloop = tls, .udp_mainloop = dtls };
    struct openconnect_info *v = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    int fds[2];
    assert(v && !pipe(fds));
    v->proto = &proto;
    v->dtls_state = DTLS_CONNECTED;
    assert(!openconnect_setup_tun_fd(v, fds[0]) && openconnect_setup_cmd_pipe(v) >= 0);
    awake = slept = set_clock = first_wake = 0;
    memset(answer_at, 0, sizeof answer_at);
    memset(dead_at, 0, sizeof dead_at);
    memset(probes, 0, sizeof probes);
    memset(dead, 0, sizeof dead);
    idle_loops = 0;
    v->ssl_times.dpd = v->dtls_times.dpd = dpd;
    v->ssl_times.last_rx = v->dtls_times.last_rx = time(NULL);
    stop_at = how_long;
    openconnect_mainloop(v, 60, 10);
    openconnect_vpninfo_free(v);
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
}

int main(void)
{
    static const double lengths[] = { 6, 9, 10, 11, 12, 30, 60, 300, 28800 };
    double nap[2] = { 0 }, many[101] = { 0 }, before[2];

    /* A connection that outlived the sleep is kept, whatever the sleep's length. */
    for (size_t i = 0; i < sizeof lengths / sizeof *lengths; i++) {
        nap[0] = lengths[i];
        for (int slow = 0; slow < 2; slow++) {
            script(1, 1, slow ? 1.9 : 0.04, nap, 0);
            run(5, 40);
            assert(!dead[0] && !dead[1]);
        }
        /* One that didn't is given up within the grace period, or when it would have
         * been anyway. (time() counts whole seconds, hence up to one more.) */
        script(0, 0, 0, nap, 0);
        run(5, 40);
        double anyway = 11 - lengths[i] - first_wake, limit = anyway > 3 ? anyway : 3;
        for (int c = 0; c < 2; c++) {
            assert(dead[c] == 1 && dead_at[c] - first_wake <= limit + 1.01);
            assert(probes[c] <= 12);
        }
    }
    puts("ok   a live connection outlasts a sleep; a dead one is given up in time");

    /* Each channel on its own. */
    nap[0] = 60;
    script(1, 0, 0.04, nap, 0);
    run(5, 30);
    assert(!dead[0] && dead[1] == 1);
    script(0, 1, 0.04, nap, 0);
    run(5, 30);
    assert(dead[0] == 1 && !dead[1]);
    puts("ok   TLS and DTLS are judged separately");

    /* Short wakes can't add up: one grace period per silence, not per sleep. */
    for (int i = 0; i < 100; i++) many[i] = 12;
    script(0, 0, 0, many, 1);
    run(5, 200);
    assert(dead[0] == 1 && dead_at[0] - first_wake <= 4.01);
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
    return 0;
}
