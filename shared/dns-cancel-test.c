// Real bridge, OpenConnect login and command pipe. Hold the resolver until
// after the caller joins and frees the session. No DNS, sockets to a server,
// or timing threshold required. A reconnect has to interrupt a held lookup too.
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>

static const char host[] = "vpn.invalid";
static const char url[] = "https://vpn.invalid/";
static const char ip[] = "192.0.2.2";
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t changed = PTHREAD_COND_INITIALIZER;
static bool hold, multiple;
static int error;
static _Atomic int calls, connects, launches;
static int release_from, release_only;
static const char ipv6[] = "2001:db8::1";

static int lookup(const char *node, const char *service, const struct addrinfo *hints,
                  struct addrinfo **res) {
    bool numeric = strcmp(node, host) != 0;
    if (!numeric) {
        pthread_mutex_lock(&lock);
        int number = ++calls;
        pthread_cond_broadcast(&changed);
        while (hold && (!release_from || number < release_from) && number != release_only)
            pthread_cond_wait(&changed, &lock);
        pthread_mutex_unlock(&lock);
        // These arguments must survive even the destruction of vpninfo.
        assert(!strcmp(node, host));
        assert(!strcmp(service, "443") && hints->ai_socktype == SOCK_STREAM);
        if (error) {
            errno = ENETDOWN;
            return error;
        }
    }
    if (!strcmp(node, ipv6)) assert(hints->ai_flags & AI_NUMERICHOST);
    if (!strcmp(node, ip)) assert(!(hints->ai_flags & AI_NUMERICHOST)); // Preserve NAT64.
    struct addrinfo h = *hints;
    h.ai_flags |= AI_NUMERICHOST | AI_NUMERICSERV;
    int rc = getaddrinfo(numeric ? node : ip, service, &h, res);
    if (!rc && !numeric && multiple)
        assert(!getaddrinfo("192.0.2.4", service, &h, &(*res)->ai_next));
    return rc;
}

static int try_connect(int fd, const struct sockaddr *addr, socklen_t len) {
    connects++;
    errno = ENETUNREACH;
    return -1;
}

#define connect try_connect
#define getaddrinfo lookup
#include "ssl.c"
#undef connect
#undef getaddrinfo

#define pthread_create(...) (launches++, pthread_create(__VA_ARGS__))
#ifdef TEST_ANDROID
static uint64_t expected_network = 5678;
static int android_getaddrinfofornetwork(uint64_t network, const char *node,
                                        const char *service, const struct addrinfo *hints,
                                        struct addrinfo **res) {
    assert(network == expected_network);
    return lookup(node, service, hints, res);
}
#include "../android/app/src/main/cpp/ocbridge.c"
static void protect(void *ctx, int fd) {}
#else
#define getaddrinfo lookup
#include "../ios/Tunnel/ocbridge.c"
#undef getaddrinfo
#endif
#undef pthread_create

static ocb_session *session(void) {
#ifdef TEST_ANDROID
    ocb_set_network(5678);
    ocb_session *s = ocb_new(url, "", "", "", NULL, NULL, NULL, protect, NULL, NULL);
#else
    ocb_session *s = ocb_new(url, "", "", "", NULL, NULL, NULL);
#endif
    assert(s);
    return s;
}

enum attempt { LOGIN, RESUME, CACHED };
struct request {
    ocb_session *s;
    enum attempt attempt;
    int result;
};

static void *run(void *arg) {
    struct request *r = arg;
    ocb_session *s = r->s;
    char err[512];
    if (r->attempt == LOGIN) {
        r->result = ocb_connect(s, err, sizeof err);
    } else if (r->attempt == RESUME) {
        r->result = ocb_resume(s, url, "test", host, ip, err, sizeof err);
    } else {
        assert(!openconnect_parse_url(s->vpn, url));
        struct sockaddr_in *peer = calloc(1, sizeof *peer);
        peer->sin_family = AF_INET;
        peer->sin_port = htons(443);
        peer->sin_addr.s_addr = htonl(0xc0000202);
        s->vpn->peer_addr = (struct sockaddr *)peer;
        s->vpn->peer_addrlen = sizeof *peer;
        r->result = connect_https_socket(s->vpn);
    }
    return NULL;
}

static void drop(enum attempt attempt, char command, bool answered) {
    int before = calls;
    ocb_session *s = session();
    if (answered) {
        struct oc_form_opt password = { .type = OC_FORM_OPT_PASSWORD, .name = "password" };
        struct oc_auth_form form = { .opts = &password };
        assert(auth_form_cb(s, &form) == OC_FORM_RESULT_OK);
        free(password._value);
    }
    struct request r = { .s = s, .attempt = attempt };
    pthread_t thread;
    assert(!pthread_create(&thread, NULL, run, &r));
    pthread_mutex_lock(&lock);
    while (calls == before) pthread_cond_wait(&changed, &lock);
    pthread_mutex_unlock(&lock);
#ifdef TEST_ANDROID
    ocb_set_network(9876); // A retry on the new network would fail the handle check.
#endif
    if (answered) assert(!ocb_cancel_unless_answered(s));
    if (command == OC_CMD_DETACH) ocb_detach(s);
    else if (command == OC_CMD_CANCEL) ocb_cancel(s);
    else assert(ocb_cancel_unless_answered(s));
    assert(!pthread_join(thread, NULL));
    assert(r.result == (attempt == CACHED ? -EINTR : command ? -1 : OCB_UNREACHABLE));
    poll_cmd_fd(s->vpn, 0);
    assert(s->vpn->got_cancel_cmd && s->vpn->cancel_type == (command ? command : OC_CMD_CANCEL));
    // Even another attempt by the library cannot re-enter the resolver.
    assert(connect_https_socket(s->vpn) == -EINTR);
    assert(calls == before + 1 && !connects);
    ocb_free(s);
}

static void release_answers(void) {
    pthread_mutex_lock(&lock);
    hold = false;
    release_from = release_only = 0;
    pthread_cond_broadcast(&changed);
    pthread_mutex_unlock(&lock);
    pthread_mutex_lock(&dns_lock);
    while (dns_workers) pthread_cond_wait(&dns_changed, &dns_lock);
    pthread_mutex_unlock(&dns_lock);
}

static struct addrinfo hints = { .ai_socktype = SOCK_STREAM, .ai_flags = AI_PASSIVE | AI_NUMERICSERV };

static void use_network(uint64_t handle) {
#ifdef TEST_ANDROID
    pthread_mutex_lock(&lock);
    expected_network = handle;
    pthread_mutex_unlock(&lock);
    ocb_set_network(handle);
#endif
}

// Four stopped lookups still hold every worker. A fresh one must do what it
// would without workers: resolve on its own thread, on the current network.
static void saturated(void) {
    int before = launches, asked = calls, expected = error;
    ocb_session *s = session();
    use_network(9876); // The old lookups stay stuck on the network that went away.
    pthread_mutex_lock(&lock);
    release_from = calls + 1;
    pthread_mutex_unlock(&lock);
    struct addrinfo *res = NULL;
    assert(!physical_getaddrinfo(s, ipv6, "443", &hints, &res));
    freeaddrinfo(res);
    assert(physical_getaddrinfo(s, host, "443", &hints, &res) == expected);
    assert(!expected == !!res);
    if (res) freeaddrinfo(res);
    s->pin_name = strdup(host);
    s->pin_ip = strdup(ip);
    assert(!pinned_getaddrinfo(s, host, "443", &hints, &res) && res);
    freeaddrinfo(res);
    assert(calls == asked + 2);
    ocb_free(s);

    // A stop can't interrupt that lookup, but its answer must go no further.
    for (int i = 0; i < 3; i++) {
        struct request r = { .s = session(), .attempt = i == 1 ? RESUME : LOGIN };
        use_network(9876);
        pthread_mutex_lock(&lock);
        release_from = 0;
        asked = calls;
        pthread_t t;
        assert(!pthread_create(&t, NULL, run, &r));
        while (calls == asked) pthread_cond_wait(&changed, &lock);
        pthread_mutex_unlock(&lock);
        if (i == 0) ocb_cancel(r.s);
        else if (i == 1) ocb_detach(r.s);
        else assert(ocb_cancel_unless_answered(r.s));
        pthread_mutex_lock(&lock);
        release_from = calls;
        // Only this lookup may return: the four before it stay stuck.
        pthread_cond_broadcast(&changed);
        pthread_mutex_unlock(&lock);
        assert(!pthread_join(t, NULL));
        assert(r.result == (i == 2 ? OCB_UNREACHABLE : -1));
        assert(calls == asked + 1 && !connects);
        ocb_free(r.s);
    }
    assert(launches == before && dns_workers == DNS_WORKER_LIMIT);
    use_network(5678);
}

static void ordinary(void) {
    ocb_session *s = session();
    struct addrinfo *res = NULL;
#ifdef TEST_ANDROID
    ocb_set_network(0);
    int started = launches;
    assert(physical_getaddrinfo(s, host, "443", &hints, &res) == EAI_AGAIN && !res);
    assert(physical_getaddrinfo(s, ipv6, "443", &hints, &res) == EAI_AGAIN && !res);
    assert(launches == started);
    ocb_set_network(5678);
#endif
    error = EAI_SYSTEM;
    assert(physical_getaddrinfo(s, host, "443", &hints, &res) == EAI_SYSTEM);
    assert(!res && errno == ENETDOWN);
    multiple = true;
    // No answer, a pin outside the answer, and a pin second in the answer.
    const int order[][3] = { {3}, {2, 4, 3}, {4, 2, 4} };
    s->pin_name = strdup(host);
    for (int i = 0; i < 3; i++) {
        error = i == 0 ? EAI_AGAIN : 0;
        s->pin_ip = strdup(i == 2 ? "192.0.2.4" : "192.0.2.3");
        assert(!pinned_getaddrinfo(s, host, "443", &hints, &res));
        struct addrinfo *a = res;
        for (int j = 0; j < 3 && order[i][j]; j++, a = a->ai_next) {
            assert(a && ntohl(((struct sockaddr_in *)a->ai_addr)->sin_addr.s_addr) ==
                        0xc0000200u + order[i][j]);
        }
        assert(!a);
        freeaddrinfo(res);
        free(s->pin_ip);
        s->pin_ip = NULL;
    }
    ocb_free(s);
    multiple = false;
    struct request r = { .s = session(), .attempt = CACHED };
    error = EAI_AGAIN;
    run(&r);
    assert(r.result < 0 && connects == 1); // Real DNS failure still tries the cached peer.
    ocb_free(r.s);
    r = (struct request){ .s = session(), .attempt = LOGIN };
    error = 0;
    int before = calls;
    run(&r);
    assert(r.result == OCB_UNREACHABLE && calls == before + 1 && connects == 2);
    ocb_free(r.s);
}

static _Atomic int pauses;
static void count_pauses(void *ctx, int level, const char *line) {
    if (strstr(line, "Caller paused the connection")) pauses++;
}

static int tun[2];
static void *run_tunnel(void *arg) {
    struct request *r = arg;
    r->result = ocb_run(r->s, tun[0], 300);
    return NULL;
}

static void await_lookup(int number) {
    struct timespec limit;
    clock_gettime(CLOCK_REALTIME, &limit);
    limit.tv_sec += 5;
    pthread_mutex_lock(&lock);
    while (calls < number && !pthread_cond_timedwait(&changed, &lock, &limit)) {}
    assert(calls == number);
    pthread_mutex_unlock(&lock);
}

static void release_only_lookup(int number) {
    pthread_mutex_lock(&lock);
    release_only = number;
    pthread_cond_broadcast(&changed);
    pthread_mutex_unlock(&lock);
}

// A running session whose reconnect is stuck in a lookup. Every request for another
// one starts a fresh lookup at once, on the network of the moment, until four are stuck.
static void reconnects(bool pinned, bool answers, char stop) {
    int before = calls, connected_before = connects;
    hold = true;
    error = answers ? 0 : EAI_AGAIN;
    pauses = 0;
    ocb_session *s = session();
    s->log = count_pauses;
    assert(!openconnect_parse_url(s->vpn, url) && !openconnect_set_cookie(s->vpn, "test"));
    if (pinned) {
        s->pin_name = strdup(host);
        s->pin_ip = strdup(ip);
        openconnect_override_getaddrinfo(s->vpn, pinned_getaddrinfo);
    }
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, tun));
    struct request r = { .s = s };
    pthread_t thread;
    assert(!pthread_create(&thread, NULL, run_tunnel, &r));
    await_lookup(before + 1);
    for (int i = 1; i < DNS_WORKER_LIMIT; i++) {
        use_network(5678 + i);
        ocb_reconnect(s);
        await_lookup(before + 1 + i);
        assert(pauses == i && connects == connected_before);
    }
    // No worker is left for the next one. It waits, and starts when any lookup ends.
    use_network(9876);
    ocb_reconnect(s);
    usleep(50000);
    assert(calls == before + DNS_WORKER_LIMIT && dns_workers == DNS_WORKER_LIMIT);
    release_only_lookup(before + 2);
    await_lookup(before + DNS_WORKER_LIMIT + 1);
    assert(pauses == DNS_WORKER_LIMIT && connects == connected_before);
    // With all four stuck again and another request waiting, a stop still returns.
    ocb_reconnect(s);
    if (stop == OC_CMD_DETACH) ocb_detach(s);
    else ocb_cancel(s);
    assert(!pthread_join(thread, NULL) && r.result < 0);
    assert(calls == before + DNS_WORKER_LIMIT + 1 && connects == connected_before);
    ocb_free(s); // The dropped lookups answer after this.
    release_answers();
    close(tun[0]);
    close(tun[1]);
    use_network(5678);
}

// A login keeps its lookup: a request that comes too early must not cost an attempt.
static void reconnect_during_login(void) {
    int before = calls, connected_before = connects;
    hold = true;
    error = 0;
    struct request r = { .s = session(), .attempt = LOGIN };
    pthread_t thread;
    assert(!pthread_create(&thread, NULL, run, &r));
    await_lookup(before + 1);
    ocb_reconnect(r.s);
    release_answers();
    assert(!pthread_join(thread, NULL));
    assert(r.result == OCB_UNREACHABLE);
    assert(calls == before + 1 && connects == connected_before + 1);
    ocb_free(r.s);
}

int main(void) {
    alarm(30); // Bound a regression that waits for DNS on shutdown.
    for (int i = 0; i < 6; i++) {
        hold = true;
        error = i % 2 ? EAI_AGAIN : 0;
        drop(LOGIN, OC_CMD_CANCEL, i % 2);
        drop(LOGIN, 0, false); // Short deadline before the password.
        drop(RESUME, OC_CMD_DETACH, false);
        drop(CACHED, OC_CMD_CANCEL, false);
        assert(DNS_WORKER_LIMIT == 4);
        saturated();
        release_answers();
    }
    ordinary();
    for (int i = 0; i < 8; i++)
        reconnects(i & 1, i & 2, i & 4 ? OC_CMD_DETACH : OC_CMD_CANCEL);
    reconnect_during_login();
    puts("DNS stop, reconnect, late answers, saturation, resolver errors and address fallback passed");
}
