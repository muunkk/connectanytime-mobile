/* The VPN's UDP socket gets a receive buffer that keeps what Wi-Fi delivers together.
 * Runs udp_connect() against the rules of each system's kernel, then for real on
 * loopback. Nothing is sent beyond this Mac. */
#include <config.h>
#include "openconnect-internal.h"
#include <sys/socket.h>
#include <arpa/inet.h>

#define MB (1024 * 1024)
#define WANTED (768 * 1024)

/* What a kernel does with SO_RCVBUF. Linux caps a request and doubles it, but not its
 * default. Darwin caps it too, and refuses a larger size on a limited socket. */
static struct kernel {
    int start, max, doubles, refuses, unreadable;
} *kernel;
static int sizes[1024], real_start, failed, errors, lines;
static char line[200];

static int test_socket(int family, int type, int proto)
{
    int fd = socket(family, type, proto);
    if (real_start)
        setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &real_start, sizeof(real_start));
    if (kernel && fd >= 0 && fd < 1024)
        sizes[fd] = kernel->start;
    return fd;
}

static int test_getsockopt(int fd, int level, int name, void *value, socklen_t *len)
{
    if (!kernel || level != SOL_SOCKET || name != SO_RCVBUF)
        return getsockopt(fd, level, name, value, len);
    if (kernel->unreadable) {
        errno = ENOPROTOOPT;
        return -1;
    }
    *(int *)value = sizes[fd];
    return 0;
}

static int test_setsockopt(int fd, int level, int name, const void *value, socklen_t len)
{
    int size = *(const int *)value;
    if (!kernel || level != SOL_SOCKET || name != SO_RCVBUF)
        return setsockopt(fd, level, name, value, len);
    if (size > kernel->max && kernel->refuses) {
        errno = ENOBUFS;
        return -1;
    }
    sizes[fd] = (size > kernel->max ? kernel->max : size) * (kernel->doubles ? 2 : 1);
    return 0;
}

#define socket(f, t, p) test_socket(f, t, p)
#define getsockopt(f, l, n, v, s) test_getsockopt(f, l, n, v, s)
#define setsockopt(f, l, n, v, s) test_setsockopt(f, l, n, v, s)
#include "ssl.c"
#undef socket
#undef getsockopt
#undef setsockopt

static void progress(void *ctx, int level, const char *fmt, ...)
{
    char text[200];
    va_list args;
    va_start(args, fmt);
    vsnprintf(text, sizeof(text), fmt, args);
    va_end(args);
    if (level == PRG_ERR)
        errors++;
    if (level == PRG_INFO && strstr(text, "receive buffer")) {
        lines++;
        strcpy(line, text);
    }
}

static void check(int ok, const char *what)
{
    printf("%s  %s\n", ok ? "ok  " : "FAIL", what);
    failed += !ok;
}

static struct openconnect_info *client(struct sockaddr_in *gateway)
{
    struct openconnect_info *vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, progress, NULL);
    vpn->peer_addrlen = sizeof(*gateway);
    vpn->peer_addr = malloc(sizeof(*gateway));
    vpn->dtls_addr = malloc(sizeof(*gateway));
    memcpy(vpn->peer_addr, gateway, sizeof(*gateway));
    memcpy(vpn->dtls_addr, gateway, sizeof(*gateway));
    errors = lines = 0;
    line[0] = 0;
    return vpn;
}

static void on(struct kernel k, int expect, const char *log, const char *what)
{
    struct sockaddr_in gateway = { .sin_family = AF_INET, .sin_port = htons(9) };
    gateway.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    struct openconnect_info *vpn = client(&gateway);
    int first, second;

    kernel = &k;
    first = udp_connect(vpn);
    second = udp_connect(vpn); /* as when DTLS is tried again */
    check(first >= 0 && second >= 0 && sizes[first] == expect && sizes[second] == expect, what);
    if (sizes[first] != expect)
        printf("      got %d, expected %d\n", sizes[first], expect);
    check(!errors && lines == !!log && (!log || !strcmp(line, log)),
          log ? "      logged once, not as an error" : "      logged nothing");
    kernel = NULL;
    close(first);
    close(second);
    openconnect_vpninfo_free(vpn);
}

/* A burst that arrives while the VPN thread is busy: 500 full-size packets, about 27 ms
 * at 200 Mb/s. The socket starts at the default of an iPhone with less than 4 GB of
 * memory, which keeps about 143. */
static void real_burst(void)
{
    enum { BURST = 500 };
    char packet[1332] = { 0 };
    int gateway = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP), fd, kept = 0;
    struct sockaddr_in addr = { .sin_family = AF_INET }, phone;
    socklen_t len = sizeof(addr);

    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(gateway, (void *)&addr, sizeof(addr)) || getsockname(gateway, (void *)&addr, &len)) {
        check(0, "loopback socket");
        return;
    }
    struct openconnect_info *vpn = client(&addr);
    real_start = 196724;
    fd = udp_connect(vpn);
    real_start = 0;
    len = sizeof(phone);
    getsockname(fd, (void *)&phone, &len);
    for (int i = 0; i < BURST; i++)
        sendto(gateway, packet, sizeof(packet), 0, (void *)&phone, sizeof(phone));
    while (recv(fd, packet, sizeof(packet), MSG_DONTWAIT) > 0)
        kept++;
    printf("      %s      kept %d of %d packets\n", line[0] ? line : "(nothing logged)\n", kept, BURST);
    check(kept == BURST, "real socket: a burst of 500 packets is kept");
    close(fd);
    close(gateway);
    openconnect_vpninfo_free(vpn);
}

int main(void)
{
    on((struct kernel){ 212992, 262144, 1 }, 524288,
       "UDP receive buffer: 524288 bytes, was 212992\n", "Android at its lowest limit: raised to that limit");
    on((struct kernel){ 212992, 8 * MB, 1 }, 2 * WANTED,
       "UDP receive buffer: 1572864 bytes, was 212992\n", "Android with a higher limit: 768 KB, doubled by Linux");
    on((struct kernel){ 4 * MB, 8 * MB, 1 }, 4 * MB,
       "UDP receive buffer: 4194304 bytes, was 4194304\n", "a default that's already larger stays");
    on((struct kernel){ 900000, 262144, 1 }, 900000,
       "UDP receive buffer: 900000 bytes, was 900000\n", "a limit below the default doesn't shrink it");
    on((struct kernel){ 786896, 8 * MB }, 786896,
       "UDP receive buffer: 786896 bytes, was 786896\n", "iPhone with 4 GB of memory or more: left as it is");
    on((struct kernel){ 196724, 4 * MB }, WANTED,
       "UDP receive buffer: 786432 bytes, was 196724\n", "iPhone with less memory");
    on((struct kernel){ 196724, 600000, 0, 1 }, WANTED / 2,
       "UDP receive buffer: 393216 bytes, was 196724\n", "a size that's refused: a smaller one is tried");
    on((struct kernel){ 196724, 0, 0, 1 }, 196724,
       "UDP receive buffer: 196724 bytes, was 196724\n", "every size refused: nothing changes");
    on((struct kernel){ 212992, 8 * MB, 1, 0, 1 }, 212992, NULL, "the size can't be read: nothing changes");
    real_burst();
    puts(failed ? "UDP receive buffer: checks FAILED" : "UDP receive buffer: all passed");
    return !!failed;
}
