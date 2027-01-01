/* The first login dial can fail without ever waiting on the command pipe. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <fcntl.h>

enum path { LOGIN, PENDING, REJOIN, PROXY };
static enum path path;
static int command_fd, protects, attempts, stats, queue_at, active;
static const char *commands;
static const char *addresses[] = { "127.0.0.2", "127.0.0.3", "127.0.0.2" };

static void protect(void *ctx, int sock)
{
    assert(protects == attempts && (fcntl(sock, F_GETFL) & O_NONBLOCK));
    active = sock;
    if (++protects == queue_at)
        assert(write(command_fd, commands, strlen(commands)) == (ssize_t)strlen(commands));
}

static int dial(int sock, const struct sockaddr *sa, socklen_t len)
{
    assert(sock == active && attempts < 3 && protects == attempts + 1);
    assert(sa->sa_family == AF_INET);
    assert(((const struct sockaddr_in *)sa)->sin_addr.s_addr == inet_addr(addresses[attempts]));
    attempts++;
    errno = path == PENDING ? EINPROGRESS : ENETUNREACH;
    return -1;
}

#define connect dial
#include "ssl.c"
#undef connect

static int lookup(void *ctx, const char *host, const char *service,
                  const struct addrinfo *hints, struct addrinfo **res)
{
    struct addrinfo h = *hints;
    h.ai_flags |= AI_NUMERICHOST | AI_NUMERICSERV;
    assert(!strcmp(host, path == PROXY ? "proxy.invalid" : "vpn.invalid"));
    for (int i = 0; i < 3; i++) {
        assert(!getaddrinfo(addresses[i], service, &h, res) && !(*res)->ai_next);
        res = &(*res)->ai_next;
    }
    return 0;
}

static void count_stats(void *ctx, const struct oc_stats *value) { stats++; }
static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void run(enum path scenario, int at, const char *bytes, int expected,
                int stop, int callbacks, const char *remaining)
{
    path = scenario;
    queue_at = at;
    commands = bytes;
    protects = attempts = stats = 0;
    struct openconnect_info *v = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(v);
    struct vpn_proto proto = *v->proto;
    proto.obtain_cookie = connect_https_socket;
    v->proto = &proto;
    command_fd = openconnect_setup_cmd_pipe(v);
    assert(command_fd >= 0);
    openconnect_override_getaddrinfo(v, lookup);
    openconnect_set_protect_socket_handler(v, protect);
    openconnect_set_stats_handler(v, count_stats);
    assert(!openconnect_parse_url(v, "https://vpn.invalid/"));
    if (path == PROXY)
        assert(!openconnect_set_http_proxy(v, "http://proxy.invalid:8080"));

    int ret = path == REJOIN ? connect_https_socket(v) : openconnect_obtain_cookie(v);
    assert(ret == (stop ? -EINTR : -EINVAL));
    assert(attempts == expected && protects == expected && stats == callbacks);
    assert(fcntl(active, F_GETFD) == -1 && errno == EBADF);
    assert(!!v->got_pause_cmd == (stop == OC_CMD_PAUSE));
    assert(!!v->got_cancel_cmd == (stop == OC_CMD_CANCEL || stop == OC_CMD_DETACH));
    if (v->got_cancel_cmd)
        assert(v->cancel_type == stop);
    char byte;
    while (*remaining)
        assert(read(v->cmd_fd, &byte, 1) == 1 && byte == *remaining++);
    assert(read(v->cmd_fd, &byte, 1) == -1 && errno == EAGAIN);
    openconnect_vpninfo_free(v);
}

int main(void)
{
    alarm(10);
    char cancel[] = { OC_CMD_CANCEL, 0 };
    char stats_only[] = { OC_CMD_STATS, OC_CMD_STATS, 0 };
    char sequence[] = { OC_CMD_STATS, OC_CMD_STATS, OC_CMD_CANCEL, OC_CMD_STATS, OC_CMD_DETACH, 0 };
    run(LOGIN, 0, "", 3, 0, 0, "");
    run(LOGIN, 1, stats_only, 3, 0, 2, "");
    run(LOGIN, 1, sequence, 1, OC_CMD_CANCEL, 2, sequence + 3);
    run(LOGIN, 2, sequence + 4, 2, OC_CMD_DETACH, 0, "");
    run(LOGIN, 1, (char[]){ OC_CMD_PAUSE, 0 }, 1, OC_CMD_PAUSE, 0, "");
    run(PENDING, 1, cancel, 1, OC_CMD_CANCEL, 0, "");
    run(LOGIN, 3, cancel, 3, 0, 0, cancel);
    run(REJOIN, 1, cancel, 3, 0, 0, cancel);
    run(PROXY, 1, cancel, 3, 0, 0, cancel);
    puts("Serial login retries and command ordering passed");
}
