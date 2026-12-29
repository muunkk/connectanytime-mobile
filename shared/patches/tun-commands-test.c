/* Exercise the real command pipe, queue and TUN writes. Only the network
 * protocol is idle, so a missed retry cannot rely on another socket wakeup. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <fcntl.h>
#include <limits.h>

enum { INTERVAL = 128, TAIL = 37, SIZE = 40 };
static struct openconnect_info *vpn;
static int cmd, replacement, switched, split;

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static void command(char c)
{
    assert(write(cmd, &c, 1) == 1);
}

static int tcp(struct openconnect_info *v, int *timeout, int readable)
{
    /* A stats-only yield must come back here before sleeping. Stop after
     * the final short batch, without waking the loop from outside. */
    if (switched) {
        assert(v->incoming_queue.count == TAIL);
        command(OC_CMD_CANCEL);
    }
    return 0;
}

static void stats(void *ctx, const struct oc_stats *s)
{
    assert(!switched && s->rx_pkts == split && s->rx_bytes == split * SIZE);
    assert(vpn->incoming_queue.count == TAIL);
    assert(!openconnect_setup_tun_fd(vpn, replacement));
    switched = 1;
}

static void enqueue(int count)
{
    unsigned char packet[SIZE] = {0x45};
    for (int i = 0; i < count; i++) {
        store_be32(packet + SIZE - 4, i);
        assert(!queue_new_packet(vpn, &vpn->incoming_queue, packet, SIZE));
    }
}

static void expect(int fd, int first, int end)
{
    unsigned char buf[SIZE + 4];
    for (int i = first; i < end; i++) {
        ssize_t n = recv(fd, buf, sizeof(buf), MSG_DONTWAIT);
        assert(n == SIZE || n == SIZE + 4); /* optional address family */
        assert(buf[n - SIZE] == 0x45 && load_be32(buf + n - 4) == i);
    }
    assert(recv(fd, buf, sizeof(buf), MSG_DONTWAIT) < 0 && errno == EAGAIN);
}

static void check_probe(int peer)
{
    /* Observe the checkpoint on its own: OpenConnect's outer select
     * still requires low fds. Neither an empty nor a failed probe yields. */
    int pipe_fd = vpn->cmd_fd, timeout = 1000;
    for (int fail = 0; fail <= 1; fail++) {
        vpn->cmd_fd = fail ? INT_MAX : pipe_fd;
        enqueue(2 * INTERVAL + 1);
        assert(!tun_mainloop(vpn, &timeout, 0, 0));
        assert(!vpn->incoming_queue.count);
        expect(peer, 0, 2 * INTERVAL + 1);
    }
    vpn->cmd_fd = pipe_fd;
    /* A previous network operation may have already read the command. */
    vpn->got_pause_cmd = 1;
    enqueue(INTERVAL + TAIL);
    assert(tun_mainloop(vpn, &timeout, 0, 0) == 1);
    assert(vpn->incoming_queue.count == TAIL);
    vpn->got_pause_cmd = 0;
    assert(!tun_mainloop(vpn, &timeout, 0, 0));
    expect(peer, 0, INTERVAL + TAIL);

    int high = fcntl(pipe_fd, F_DUPFD, FD_SETSIZE);
    if (high >= 0)
        vpn->cmd_fd = high;
    else
        assert(errno == EINVAL || errno == EMFILE); /* low host fd limit */
    command(OC_CMD_CANCEL);
    enqueue(INTERVAL + TAIL);
    assert(tun_mainloop(vpn, &timeout, 0, 0) == 1);
    assert(vpn->incoming_queue.count == TAIL);
    expect(peer, 0, INTERVAL);
    vpn->cmd_fd = pipe_fd;
    if (high >= 0)
        close(high);
}

static void make_tun(int fd[2], int type)
{
    int len = 524288;
    assert(!socketpair(AF_UNIX, type, 0, fd));
    assert(!setsockopt(fd[0], SOL_SOCKET, SO_SNDBUF, &len, sizeof(len)));
    assert(!setsockopt(fd[1], SOL_SOCKET, SO_RCVBUF, &len, sizeof(len)));
}

static void run(int action, int blocked)
{
    int old[2], next[2];
    switched = 0;
    split = blocked ? 0 : INTERVAL;
    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    struct vpn_proto proto = *vpn->proto;
    proto.tcp_mainloop = tcp;
    proto.vpn_close_session = NULL;
    vpn->proto = &proto;
    vpn->ip_info.mtu = 1400;
    cmd = openconnect_setup_cmd_pipe(vpn);
    assert(cmd >= 0);
    openconnect_set_stats_handler(vpn, stats);
    make_tun(next, SOCK_DGRAM);
    replacement = next[0];
    make_tun(old, blocked ? SOCK_STREAM : SOCK_DGRAM);
    assert(!openconnect_setup_tun_fd(vpn, old[0]));
    if (blocked) {
        char fill[1024] = {0};
        while (write(old[0], fill, sizeof(fill)) > 0) {}
        while (write(old[0], fill, 1) > 0) {}
        assert(errno == EAGAIN || errno == ENOBUFS);
    }

    if (!action) {
        check_probe(old[1]);
    } else {
        enqueue(split + TAIL);
        command(action);
        if (action == OC_CMD_PAUSE)
            command(OC_CMD_DETACH);
        int ret = openconnect_mainloop(vpn, 0, 0);
        assert(switched == (action == OC_CMD_STATS));
        if (action == OC_CMD_PAUSE) {
            assert(!ret && vpn->incoming_queue.count == TAIL);
            /* The next command must still be waiting after pause. */
            ret = openconnect_mainloop(vpn, 0, 0);
            assert(ret == -ECONNABORTED && !vpn->incoming_queue.count);
        } else {
            assert(ret == (action == OC_CMD_DETACH ? -ECONNABORTED : -EINTR));
            assert(vpn->incoming_queue.count == (switched ? 0 : TAIL));
        }
        int delivered = split + TAIL - vpn->incoming_queue.count;
        assert(vpn->stats.rx_pkts == delivered && vpn->stats.rx_bytes == delivered * SIZE);
        if (!blocked)
            expect(old[1], 0, switched ? split : delivered);
        expect(next[1], split, switched ? delivered : split);
    }
    openconnect_vpninfo_free(vpn);
    close(old[0]);
    close(old[1]);
    close(next[0]);
    close(next[1]);
}

int main(void)
{
    alarm(10);
    run(OC_CMD_CANCEL, 0);
    run(OC_CMD_DETACH, 0);
    run(OC_CMD_PAUSE, 0);
    run(OC_CMD_STATS, 0);
    run(OC_CMD_STATS, 1);
    run(0, 0);
    return 0;
}
