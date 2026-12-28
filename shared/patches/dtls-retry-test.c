#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <time.h>
#include <poll.h>

static int attempts;

static void protect(void *ctx, int fd)
{
    attempts++;
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static int64_t now_ms(void)
{
    struct timespec now;
    assert(!clock_gettime(CLOCK_MONOTONIC, &now));
    return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

int main(void)
{
    struct openconnect_info *vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    vpn->peer_addrlen = sizeof(struct sockaddr_in);
    vpn->peer_addr = calloc(1, vpn->peer_addrlen);
    vpn->dtls_addr = calloc(1, vpn->peer_addrlen);
    vpn->peer_addr->sa_family = vpn->dtls_addr->sa_family = AF_INET;
    vpn->dtls_cipher = strdup("OC-DTLS1_2-AES128-GCM");
    struct sockaddr_in *addr = (struct sockaddr_in *)vpn->dtls_addr;
    addr->sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    int peer = socket(AF_INET, SOCK_DGRAM, 0);
    assert(peer >= 0 && !bind(peer, vpn->dtls_addr, vpn->peer_addrlen));
    assert(!getsockname(peer, vpn->dtls_addr, &vpn->peer_addrlen));
    vpn->peer_addrlen = 0; /* Force UDP connect to fail locally. */
    openconnect_set_protect_socket_handler(vpn, protect);
    vpn->dtls_state = DTLS_SLEEPING;
    vpn->dtls_attempt_period = 60;

    /* A failed handshake already has its own, longer deadline. */
    vpn->new_dtls_started = time(NULL);
    int timeout = INT_MAX;
    assert(!dtls_mainloop(vpn, &timeout, 0));
    assert(!attempts && timeout > 1000 && timeout <= 60000);
    vpn->new_dtls_started -= 61;

    int64_t before = now_ms();
    timeout = INT_MAX;
    assert(!dtls_mainloop(vpn, &timeout, 0));
    assert(attempts == 1 && timeout == 1000);
    int64_t deadline = vpn->dtls_socket_retry_ms;
    assert(deadline >= before + 1000 && deadline <= now_ms() + 1000);

    /* Productive TCP passes restart the poll timeout, never the deadline. */
    for (int i = 0; i < 4096; i++) {
        timeout = i % 2 ? INT_MAX : 7;
        assert(!dtls_mainloop(vpn, &timeout, 0));
        assert(timeout > 0 && timeout <= (i % 2 ? 1000 : 7));
        assert(attempts == 1 && vpn->dtls_socket_retry_ms == deadline);
    }
    /* Restore a valid destination without a command or a network event.
     * Let the deadline expire naturally and observe the first datagram. */
    vpn->peer_addrlen = sizeof(*addr);
    assert(!sleep(1));
    timeout = 7;
    assert(!dtls_mainloop(vpn, &timeout, 0));
    assert(attempts == 2 && vpn->dtls_state == DTLS_CONNECTING);
    assert(!vpn->dtls_socket_retry_ms && timeout <= 7);
    char buf[2048];
    struct pollfd readable = { .fd = peer, .events = POLLIN };
    assert(poll(&readable, 1, 1000) == 1);
    assert(recv(peer, buf, sizeof(buf), MSG_DONTWAIT) > 0);

    /* A silent peer times out through the normal handshake path. */
    vpn->new_dtls_started -= 13;
    timeout = INT_MAX;
    assert(!dtls_mainloop(vpn, &timeout, 0));
    assert(vpn->dtls_state == DTLS_SLEEPING && timeout == 60000);
    timeout = INT_MAX;
    assert(!dtls_mainloop(vpn, &timeout, 0));
    assert(attempts == 2 && timeout >= 59000 && timeout <= 60000);
    close(peer);

    vpn->peer_addrlen = 0;
    vpn->new_dtls_started -= 61;
    timeout = 7;
    assert(!dtls_mainloop(vpn, &timeout, 0));
    assert(attempts == 3 && timeout == 7);

    /* An explicit reconnect and the close/reset from OC_CMD_PAUSE both
     * bypass the old network's deadline. */
    vpn->dtls_need_reconnect = 1;
    assert(dtls_mainloop(vpn, &timeout, 0) == 1 && attempts == 4);
    assert(!dtls_mainloop(vpn, &timeout, 0) && attempts == 4);
    dtls_close(vpn);
    vpn->new_dtls_started = 0;
    assert(!dtls_mainloop(vpn, &timeout, 0) && attempts == 5);
    openconnect_vpninfo_free(vpn);
    puts("DTLS socket retry checks passed");
    return 0;
}
