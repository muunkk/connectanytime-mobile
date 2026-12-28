/* No socket wakes after the first read. All subsequent records are in TLS. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <limits.h>
#include <sys/ioctl.h>
#include <openssl/ssl.h>

enum { INTERVAL = 128 };
static struct openconnect_info *vpn;
static int idle, cmd, replacement, records, replies, callbacks, stop;

int SSL_read(SSL *ssl, void *buf, int size)
{
    unsigned char *p = buf;
    assert(size >= 28);
    if (idle) {
        if (records == 4 * INTERVAL)
            return -1;
        memcpy(p, "STF\1\0\0\0\0", 8);
        p[6] = ++records == 1 ? AC_PKT_DPD_OUT : AC_PKT_KEEPALIVE;
        return 8;
    }
    records++;
    assert(records <= 3 * INTERVAL);
    int burst = (records - 1) / INTERVAL;
    int offset = (records - 1) % INTERVAL + 1;
    if (offset == 10) {
        char command = stop ? stop : burst == 2 ? OC_CMD_CANCEL : OC_CMD_STATS;
        assert(write(cmd, &command, 1) == 1);
    }
    memcpy(p, "STF\1\0\0\0\0", 8);
    if (offset == INTERVAL) {
        p[6] = AC_PKT_DPD_OUT;
    } else if (stop || (burst && offset == 1)) {
        memset(p + 8, 0, 20);
        p[5] = 20;
        p[8] = 0x45;
        p[9] = burst;
        return 28;
    } else {
        p[6] = AC_PKT_KEEPALIVE;
    }
    return 8;
}

int SSL_get_error(const SSL *ssl, int ret)
{
    assert(idle && ret == -1);
    return SSL_ERROR_WANT_READ;
}

int SSL_write(SSL *ssl, const void *buf, int size)
{
    assert(size == 8 && ((const unsigned char *)buf)[6] == AC_PKT_DPD_RESP);
    replies++;
    assert(records == (idle ? 4 : replies) * INTERVAL);
    return size;
}

static void stats(void *ctx, const struct oc_stats *s)
{
    callbacks++;
    assert(!stop && callbacks <= 2);
    assert(records == callbacks * INTERVAL && replies == callbacks);
    /* First yield was control-only. The second has a packet stuck on
     * the old TUN. Switch here, just like Android's stats callback. */
    assert(vpn->incoming_queue.count == callbacks - 1);
    if (callbacks == 2)
        assert(!openconnect_setup_tun_fd(vpn, replacement));
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void run(int command)
{
    int wire[2], tun[2], next[2];
    stop = command;
    callbacks = records = replies = 0;
    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn && !socketpair(AF_UNIX, SOCK_STREAM, 0, wire));
    vpn->ssl_fd = wire[0];
    monitor_fd_new(vpn, ssl);
    monitor_read_fd(vpn, ssl);
    vpn->https_ctx = SSL_CTX_new(TLS_client_method());
    assert(vpn->https_ctx);
    vpn->https_ssl = SSL_new(vpn->https_ctx);
    assert(vpn->https_ssl);
    vpn->ip_info.mtu = 1400;
    struct vpn_proto proto = *vpn->proto;
    proto.vpn_close_session = NULL;
    vpn->proto = &proto;
    cmd = openconnect_setup_cmd_pipe(vpn);
    assert(cmd >= 0);
    openconnect_set_stats_handler(vpn, stats);
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, tun));
    assert(!openconnect_setup_tun_fd(vpn, tun[0]));
    char fill[1024] = {0};
    while (write(tun[0], fill, sizeof(fill)) > 0) {}
    while (write(tun[0], fill, 1) > 0) {}
    assert(errno == EAGAIN || errno == EWOULDBLOCK || errno == ENOBUFS);
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, next));
    replacement = next[0];

    if (!stop) {
        /* Neither an empty pipe nor a failed FIONREAD should interrupt
         * the drain. Restore the real pipe before entering the main loop. */
        int pipe_fd = vpn->cmd_fd;
        idle = 1;
        for (int failed = 0; failed <= 1; failed++) {
            int timeout = 1000, bytes = -1;
            vpn->cmd_fd = failed ? INT_MAX : pipe_fd;
            int rc = ioctl(vpn->cmd_fd, FIONREAD, &bytes);
            assert(failed ? rc == -1 && errno == EBADF : !rc && !bytes);
            assert(!cstp_mainloop(vpn, &timeout, 1));
            assert(records == 4 * INTERVAL && replies == 1);
            records = replies = 0;
        }
        vpn->cmd_fd = pipe_fd;
        idle = 0;
    }
    int ret = openconnect_mainloop(vpn, 0, 0);
    assert(ret == (stop == OC_CMD_PAUSE ? 0 : stop == OC_CMD_DETACH ? -ECONNABORTED : -EINTR));
    if (stop) {
        assert(records == INTERVAL && replies == 1 && !callbacks);
        assert(vpn->incoming_queue.count == INTERVAL - 1);
    } else {
        assert(records == 3 * INTERVAL && replies == 3 && callbacks == 2);
        assert(!vpn->incoming_queue.count);
        for (int i = 1; i <= 2; i++) {
            unsigned char packet[32];
            int n = read(next[1], packet, sizeof(packet));
            assert(n == 20 || n == 24); /* optional address family */
            assert(packet[n - 20] == 0x45 && packet[n - 19] == i);
        }
    }
    openconnect_vpninfo_free(vpn);
    close(wire[1]);
    close(tun[0]);
    close(tun[1]);
    close(next[0]);
    close(next[1]);
}

int main(void)
{
    alarm(10);
    run(OC_CMD_CANCEL);
    run(OC_CMD_DETACH);
    run(OC_CMD_PAUSE);
    run(0);
    return 0;
}
