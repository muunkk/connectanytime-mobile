/* From either Vendor directory:
 * bash -c 'set -euo pipefail; source ../../shared/host-tests.sh; run_test patched ../../shared/patches/dtls-retry-test.c -Werror'
 */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <time.h>

static int attempts, protects;

int connect(int fd, const struct sockaddr *addr, socklen_t len)
{
    assert(addr->sa_family == AF_INET);
    attempts++;
    errno = ENETUNREACH;
    return -1;
}

static void protect(void *ctx, int fd)
{
    protects++;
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
    vpn->dtls_cipher = strdup("test");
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
    vpn->dtls_socket_retry_ms -= 1000;
    timeout = 7;
    assert(!dtls_mainloop(vpn, &timeout, 0));
    assert(attempts == 2 && timeout == 7);

    /* An explicit reconnect and the close/reset from OC_CMD_PAUSE both
     * bypass the old network's deadline. */
    vpn->dtls_need_reconnect = 1;
    assert(dtls_mainloop(vpn, &timeout, 0) == 1 && attempts == 3);
    assert(!dtls_mainloop(vpn, &timeout, 0) && attempts == 3);
    dtls_close(vpn);
    vpn->new_dtls_started = 0;
    assert(!dtls_mainloop(vpn, &timeout, 0) && attempts == 4);
    assert(protects == attempts);
    openconnect_vpninfo_free(vpn);
    puts("DTLS socket retry checks passed");
    return 0;
}
