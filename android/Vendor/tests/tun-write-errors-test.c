/* Run the patched main loop and command pipe with scripted TUN writes. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>

static struct openconnect_info *vpn;
static int cmd, replacement, switched, attempts, messages;
static char stop;
static const int *errors;
static int length;
static char logs[8][160];

static ssize_t tun_write(int fd, const void *data, size_t len)
{
    assert(fd == vpn->tun_fd && attempts < length);
    /* Check that a blocked packet is retried in order, including after a switch. */
    assert(load_be32((const unsigned char *)data + len - 4) == vpn->stats.rx_pkts);
    int error = errors[attempts++];
    if (attempts == length)
        assert(write(cmd, &stop, 1) == 1);
    if (!error)
        return len;
    errno = error;
    return -1;
}

#define write tun_write
#include "tun.c"
#undef write

static void progress(void *ctx, int level, const char *fmt, ...)
{
    if (level != PRG_ERR)
        return;
    assert(messages < ARRAY_SIZE(logs));
    va_list args;
    va_start(args, fmt);
    vsnprintf(logs[messages++], sizeof(logs[0]), fmt, args);
    va_end(args);
    errno = EINVAL; /* reporting the previous run must not change the next reason */
}

static void expect(int index, unsigned int count, int error)
{
    char line[160];
    if (count == 1)
        snprintf(line, sizeof(line), "Failed to write incoming packet: %s\n", strerror(error));
    else
        snprintf(line, sizeof(line), "Failed to write %u incoming packets: %s\n", count, strerror(error));
    assert(index < messages && !strcmp(logs[index], line));
}

static void swap(void *ctx, const struct oc_stats *stats)
{
    assert(!switched && stats->rx_pkts == 2 && vpn->incoming_queue.count == 2);
    assert(messages == 1);
    expect(0, 2, ENOMEM);
    assert(!openconnect_setup_tun_fd(vpn, replacement));
    switched = 1;
}

static int tcp(struct openconnect_info *v, int *timeout, int readable)
{
    return 1; /* run the next pass immediately after a switch */
}

static void run(const int *script, int size, char command)
{
    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, pair));
    replacement = pair[1];
    errors = script;
    length = size;
    stop = command == OC_CMD_STATS ? OC_CMD_CANCEL : command;
    attempts = messages = switched = 0;
    vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, progress, NULL);
    assert(vpn);
    struct vpn_proto proto = *vpn->proto;
    proto.tcp_mainloop = tcp;
    proto.vpn_close_session = NULL;
    vpn->proto = &proto;
    vpn->ip_info.mtu = 1400;
    assert(!openconnect_setup_tun_fd(vpn, pair[0]));
    openconnect_set_stats_handler(vpn, swap);
    cmd = openconnect_setup_cmd_pipe(vpn);
    assert(cmd >= 0);
    /* Switch cases block once and retry the same packet on the new fd. */
    int consumed = size;
    if (command == OC_CMD_STATS) {
        consumed--;
        assert(write(cmd, &command, 1) == 1);
    }
    unsigned char packet[40] = {0x45};
    for (int i = 0; i < consumed; i++) {
        store_be32(packet + sizeof(packet) - 4, i);
        assert(!queue_new_packet(vpn, &vpn->incoming_queue, packet, sizeof(packet)));
    }
    int ret = openconnect_mainloop(vpn, 0, 0);
    assert(ret == (command == OC_CMD_DETACH ? -ECONNABORTED : -EINTR));
    assert(switched == (command == OC_CMD_STATS));
    assert(attempts == size && !vpn->incoming_queue.count);
    assert(vpn->stats.rx_pkts == consumed && vpn->stats.rx_bytes == consumed * sizeof(packet));
    openconnect_vpninfo_free(vpn);
    close(pair[0]);
    close(pair[1]);
}

int main(void)
{
    alarm(10);
    int mixed[] = {0, EIO, 0, EIO, EIO, EINTR, EINTR, 0, EINTR};
    run(mixed, ARRAY_SIZE(mixed), OC_CMD_CANCEL);
    assert(messages == 4);
    expect(0, 1, EIO);
    expect(1, 2, EIO);
    expect(2, 2, EINTR);
    expect(3, 1, EINTR);

    int blocked[] = {ENOMEM, ENOMEM, EAGAIN, ENOMEM, ENOMEM};
    run(blocked, ARRAY_SIZE(blocked), OC_CMD_STATS);
    assert(messages == 2);
    expect(1, 2, ENOMEM);
    blocked[2] = ENOBUFS;
    run(blocked, ARRAY_SIZE(blocked), OC_CMD_STATS);
    assert(messages == 2);
    expect(1, 2, ENOMEM);

    int burst[4096] = {0};
    run(burst, ARRAY_SIZE(burst), OC_CMD_CANCEL);
    assert(!messages);
    for (int i = 0; i < ARRAY_SIZE(burst); i++)
        burst[i] = ENOMEM;
    run(burst, ARRAY_SIZE(burst), OC_CMD_DETACH);
    assert(messages == 1);
    expect(0, ARRAY_SIZE(burst), ENOMEM);
    puts("TUN write error counts, retry order and statistics passed");
}
