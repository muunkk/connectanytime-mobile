/* Two real TCP listeners on loopback. Control readiness in OpenConnect's poll
 * so the test doesn't depend on either family winning a scheduling race. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <fcntl.h>
#include <poll.h>

enum scenario { FAST, SYN_RESENT, FIRST, SECOND, TIE, READY_AT_TIMEOUT, FIRST_FIN, FIRST_RESET,
                REFUSE_FIRST, REFUSE_SECOND, REFUSE_BOTH, CANCEL_EARLY, CANCEL_AT_TIMEOUT,
                CANCEL, PAUSE, DETACH, REJOIN, COOKIE, CACHED, RETRY };
static enum scenario test;
static int listener[2], peer[2];
static int v4first, port, command_fd, lookups, protects, attempts, polls, fd[2];
static const char *ip[] = { "::1", "127.0.0.1" };
static int elapsed;

static int test_clock(clockid_t clock, struct timespec *ts)
{
    assert(clock == CLOCK_MONOTONIC);
    *ts = (struct timespec){ .tv_sec = elapsed / 1000, .tv_nsec = elapsed % 1000 * 1000000 };
    return 0;
}

static void protect(void *ctx, int sock)
{
    assert(protects == attempts && protects < 2);
    assert(fcntl(sock, F_GETFD) & FD_CLOEXEC);
    assert(fcntl(sock, F_GETFL) & O_NONBLOCK);
    fd[protects++] = sock;
    if (test == REFUSE_BOTH || (test == REFUSE_FIRST && !attempts) ||
        (test == REFUSE_SECOND && attempts)) {
        // Android's void protection callback substitutes an inert fd on refusal.
        int inert = open("/dev/null", O_RDONLY);
        assert(inert >= 0 && dup2(inert, sock) == sock);
        close(inert);
    }
}

static int dial(int sock, const struct sockaddr *sa, socklen_t len)
{
    assert(protects == attempts + 1 && sock == fd[attempts]);
    assert(sa->sa_family == ((v4first ^ attempts) ? AF_INET : AF_INET6));
    int i = attempts++;
    int result = connect(sock, sa, len);
    int error = errno;
    // Ensure even an immediately cancelled TCP connection has an observer.
    if (!result || error == EINPROGRESS) {
        peer[i] = accept(listener[v4first ^ i], NULL, NULL);
        assert(peer[i] >= 0);
    } else {
        assert(error == ENOTSOCK);
        peer[i] = -1;
    }
    errno = error;
    return result;
}

static int readiness(struct pollfd *p, nfds_t count, int timeout)
{
    assert(count == 3 && ++polls < 20);
    if (attempts == 1 && p[0].fd >= 0 && test != FAST && test != CANCEL_EARLY) {
        assert(timeout == 1250 - elapsed);
        if (test == SYN_RESENT) {
            // Still only one socket when an answer to a resent SYN arrives.
            if (elapsed)
                return poll(p, count, timeout);
            elapsed = 1100;
            errno = EINTR;
            return -1;
        }
        if (test == SECOND && !elapsed) {
            // Signals must not restart the head start.
            elapsed = 100;
            errno = EINTR;
            return -1;
        }
        if (timeout && test == CANCEL_AT_TIMEOUT) {
            // Queue a stop just after poll decided to report a timeout.
            char cmd = OC_CMD_CANCEL;
            assert(write(command_fd, &cmd, 1) == 1);
        }
        if (!timeout && (test == CANCEL_AT_TIMEOUT || test == READY_AT_TIMEOUT))
            return poll(p, count, 0);
        elapsed = 1250;
        return 0; // Simulate the first family's head start expiring.
    }
    if ((test == CANCEL_EARLY && attempts == 1) ||
        (test >= CANCEL && test <= DETACH && attempts == 2)) {
        char cmd = test == PAUSE ? OC_CMD_PAUSE : test == DETACH ? OC_CMD_DETACH : OC_CMD_CANCEL;
        assert(write(command_fd, &cmd, 1) == 1);
    }
    if (attempts == 2 && p[0].fd >= 0 && (test == FIRST_FIN || test == FIRST_RESET)) {
        // Lose the first path while the second still appears pending.
        if (test == FIRST_RESET) {
            struct linger reset = { 1, 0 };
            assert(!setsockopt(peer[0], SOL_SOCKET, SO_LINGER, &reset, sizeof(reset)));
        }
        close(peer[0]);
        peer[0] = -1;
        struct pollfd closed = { fd[0], POLLIN, 0 };
        assert(poll(&closed, 1, 1000) == 1);
        p[1].fd = -1;
        int n = poll(p, count, 1000);
        p[1].fd = fd[1];
        assert(n == 1 && p[0].revents);
        return n;
    }
    if (attempts == 2 && (test == FIRST || test == SECOND)) {
        int loser = test == FIRST ? 1 : 0;
        assert(p[0].fd == fd[0] && p[1].fd == fd[1]);
        p[loser].fd = -1;
        int n = poll(p, count, timeout);
        p[loser].fd = fd[loser];
        return n;
    }
    if (attempts == 2 && test == TIE)
        assert(write(peer[0], "y", 1) == 1);
    int n = poll(p, count, timeout);
    if (attempts == 2 && (test == TIE || test == CANCEL))
        assert((p[0].revents & POLLOUT) && (p[1].revents & POLLOUT));
    return n;
}

#define connect dial
#define poll readiness
#define clock_gettime test_clock
#include "ssl.c"
#undef clock_gettime
#undef poll
#undef connect

static int lookup(void *ctx, const char *host, const char *service,
                  const struct addrinfo *hints, struct addrinfo **res)
{
    struct addrinfo h = *hints;
    h.ai_flags |= AI_NUMERICHOST | AI_NUMERICSERV;
    assert(!strcmp(host, "vpn.invalid") && atoi(service) == port);
    lookups++;
    if (test == RETRY && lookups == 1)
        return EAI_AGAIN;
    assert(!getaddrinfo(ip[v4first], service, &h, res));
    assert(!getaddrinfo(ip[!v4first], service, &h, &(*res)->ai_next));
    return 0;
}

static int login(struct openconnect_info *v)
{
    if (test == RETRY)
        assert(connect_https_socket(v) == -EINVAL);
    return connect_https_socket(v);
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void run(void)
{
    struct openconnect_info *v = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(v);
    // Exercise the real login gate, stopping at TCP instead of starting TLS.
    struct vpn_proto proto = *v->proto;
    proto.obtain_cookie = login;
    v->proto = &proto;
    command_fd = openconnect_setup_cmd_pipe(v);
    assert(command_fd >= 0);
    openconnect_override_getaddrinfo(v, lookup);
    openconnect_set_protect_socket_handler(v, protect);
    char url[64];
    snprintf(url, sizeof(url), "https://vpn.invalid:%d/", port);
    assert(!openconnect_parse_url(v, url));
    if (test == COOKIE)
        assert(!openconnect_set_cookie(v, "synthetic"));
    if (test == CACHED) {
        struct addrinfo *a;
        char service[8];
        snprintf(service, sizeof(service), "%d", port);
        lookup(NULL, "vpn.invalid", service, &(struct addrinfo){ .ai_socktype = SOCK_STREAM }, &a);
        v->peer_addrlen = a->ai_addrlen;
        v->peer_addr = malloc(a->ai_addrlen);
        memcpy(v->peer_addr, a->ai_addr, a->ai_addrlen);
        freeaddrinfo(a);
    }
    attempts = protects = lookups = polls = elapsed = 0;
    int out = test == REJOIN ? connect_https_socket(v) : openconnect_obtain_cookie(v);
    assert(lookups == 1 + (test == RETRY) && !!polls == (test < REJOIN));
    int single = test == FAST || test == SYN_RESENT || test == READY_AT_TIMEOUT || test == CANCEL_EARLY ||
                 test == CANCEL_AT_TIMEOUT || test >= REJOIN;
    assert(attempts == (single ? 1 : 2));
    assert(protects == attempts);
    int winner = -1;
    if (test == REFUSE_BOTH) {
        assert(out == -EINVAL);
    } else if (test >= CANCEL_EARLY && test <= DETACH) {
        assert(out == -EINTR);
        if (test == PAUSE) assert(v->got_pause_cmd);
        else assert(v->got_cancel_cmd && v->cancel_type == (test == DETACH ? OC_CMD_DETACH : OC_CMD_CANCEL));
    } else {
        winner = test == SECOND || test == REFUSE_FIRST || test == FIRST_FIN || test == FIRST_RESET;
        int v4 = v4first ^ winner;
        assert(out >= 0 && out == fd[winner]);
        assert(v->peer_addr->sa_family == (v4 ? AF_INET : AF_INET6));
        assert(!strcmp(v->ip_info.gateway_addr, ip[v4]));
        assert(!strcmp(v->unique_hostname, v4 ? ip[v4] : "[::1]"));
        assert(!strcmp(openconnect_get_dnsname(v), "vpn.invalid"));
        if (test == TIE) {
            // The first address wins a tie, with all its bytes intact.
            struct pollfd readable = { out, POLLIN, 0 };
            char byte;
            assert(poll(&readable, 1, 1000) == 1);
            assert(read(out, &byte, 1) == 1 && byte == 'y');
        }
        assert(write(out, "x", 1) == 1);
        close(out);
    }
    for (int i = 0; i < attempts; i++) {
        assert(fcntl(fd[i], F_GETFD) == -1 && errno == EBADF);
        if (peer[i] < 0)
            continue;
        char byte;
        int n = read(peer[i], &byte, 1);
        assert(i == winner ? n == 1 && byte == 'x' : n == 0);
        close(peer[i]);
    }
    openconnect_vpninfo_free(v);
}

static void exclusions(void)
{
    struct openconnect_info v = { .hostname = "vpn.invalid" };
    struct addrinfo b = { .ai_family = AF_INET, .ai_socktype = SOCK_STREAM };
    struct addrinfo a = { .ai_family = AF_INET6, .ai_socktype = SOCK_STREAM };
    assert(!direct_pair(&v, &a));
    a.ai_next = &b;
    assert(direct_pair(&v, &a));
    b.ai_next = &(struct addrinfo){ 0 };
    assert(!direct_pair(&v, &a));
    b.ai_next = NULL;
    b.ai_family = AF_INET6;
    assert(!direct_pair(&v, &a));
    b.ai_family = AF_INET;
    v.proxy = "proxy.invalid";
    assert(!direct_pair(&v, &a));
    v.proxy = NULL;
    v.unique_hostname = "127.0.0.1";
    assert(!direct_pair(&v, &a));
    v.unique_hostname = NULL;
    v.cookies = &(struct oc_vpn_option){ 0 };
    assert(!direct_pair(&v, &a));
    v.cookies = NULL;
    v.hostname = "[::1]";
    assert(!direct_pair(&v, &a));
}

int main(void)
{
    exclusions();
    alarm(30);
    struct sockaddr_in6 a = { .sin6_family = AF_INET6, .sin6_addr = IN6ADDR_LOOPBACK_INIT };
    struct sockaddr_in b = { .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
    listener[0] = socket(AF_INET6, SOCK_STREAM, 0);
    listener[1] = socket(AF_INET, SOCK_STREAM, 0);
    socklen_t len = sizeof(a);
    assert(!bind(listener[0], (struct sockaddr *)&a, len));
    assert(!getsockname(listener[0], (struct sockaddr *)&a, &len));
    b.sin_port = a.sin6_port;
    port = ntohs(a.sin6_port);
    assert(!bind(listener[1], (struct sockaddr *)&b, sizeof(b)));
    assert(!listen(listener[0], 4) && !listen(listener[1], 4));
    for (v4first = 0; v4first <= 1; v4first++)
        for (test = FAST; test <= RETRY; test++)
            run();
    close(listener[0]);
    close(listener[1]);
    puts("Initial TCP fallback, protection, stops, peer selection and serial controls passed");
}
