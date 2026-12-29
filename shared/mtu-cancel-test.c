/* Real MTU search and command pipe, simulated DTLS transport. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>

enum { MTU = 1406, BURST = 32768 };
struct scenario {
    char command;
    int signal_at_read, failures, unrelated, timeouts, consume, stopped;
    int writes, reads, errors, switches;
};

static int cancelled(void *ctx)
{
    return ((struct scenario *)ctx)->stopped;
}

static void send_cmd(struct openconnect_info *v)
{
    struct scenario *s = v->cbdata;
    if (s->command == OC_CMD_CANCEL || s->command == OC_CMD_DETACH)
        s->stopped = 1; /* Both bridges set this before signalling the pipe. */
    assert(write(v->cmd_fd_write, &s->command, 1) == 1);
}

static int send_probe(struct openconnect_info *v, void *buf, size_t len)
{
    struct scenario *s = v->cbdata;
    assert(*(unsigned char *)buf == AC_PKT_DPD_OUT);
    if (++s->writes == 1 && s->command && !s->signal_at_read) {
        send_cmd(v);
        if (s->consume) {
            poll_cmd_fd(v, 0); /* The socket wait already handled the command. */
            return -EINTR;
        }
    }
    return s->writes <= s->failures ? -EIO : (int)len;
}

static int receive(struct openconnect_info *v, void *buf, size_t len, unsigned ms)
{
    struct scenario *s = v->cbdata;
    assert(ms > 0 && ms <= 50);
    if (++s->reads == s->signal_at_read)
        send_cmd(v);
    if (s->reads <= s->unrelated) {
        *(unsigned char *)buf = s->reads % 2 ? AC_PKT_KEEPALIVE : AC_PKT_DPD_RESP;
        return 1; /* A heartbeat or a reply to a different probe. */
    }
    if (s->reads <= s->unrelated + s->timeouts)
        return -ETIMEDOUT;
    *(unsigned char *)buf = AC_PKT_DPD_RESP;
    return (int)len;
}

#define openconnect_dtls_write send_probe
#define openconnect_dtls_read receive
#include "dtls.c"

static void stats(void *ctx, const struct oc_stats *stats)
{
    ((struct scenario *)ctx)->switches++;
}

static void progress(void *ctx, int level, const char *fmt, ...)
{
    if (level == PRG_ERR) ((struct scenario *)ctx)->errors++;
}

static void check(struct scenario s, int mtu, int writes, int reads, int errors)
{
    struct openconnect_info *v = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, progress, &s);
    assert(v && openconnect_setup_cmd_pipe(v) >= 0);
    openconnect_set_stats_handler(v, stats);
    openconnect_set_mtu_cancel_handler(v, cancelled);
    struct sockaddr peer = { .sa_family = AF_INET };
    v->peer_addr = &peer;
    v->ip_info.mtu = MTU;
    unsigned char buf[MTU + 1];
    assert(probe_mtu(v, buf) == mtu);
    assert(s.writes == writes && s.reads == reads && s.errors == errors);
    assert(!s.switches && !v->got_cancel_cmd);
    assert(!!v->got_pause_cmd == s.consume);
    poll_cmd_fd(v, 0);
    if (s.command == OC_CMD_CANCEL || s.command == OC_CMD_DETACH)
        assert(v->got_cancel_cmd && v->cancel_type == s.command);
    assert(s.switches == (s.command == OC_CMD_STATS));
    v->peer_addr = NULL;
    openconnect_vpninfo_free(v);
}

int main(void)
{
    for (int i = 0; i < 2; i++) {
        char cmd = i ? OC_CMD_DETACH : OC_CMD_CANCEL;
        check((struct scenario){ .command = cmd, .failures = MTU }, 0, 1, 0, 0);
        check((struct scenario){ .command = cmd, .unrelated = BURST }, 0, 1, 0, 0);
        check((struct scenario){ .command = cmd, .unrelated = BURST, .signal_at_read = 17 },
              0, 1, 17, 0);
        /* A stop racing the timeout must prevent the next send. */
        check((struct scenario){ .command = cmd, .timeouts = 1, .signal_at_read = 1 },
              0, 1, 1, 0);
    }
    check((struct scenario){ .stopped = 1 }, 0, 0, 0, 0);
    check((struct scenario){ .command = OC_CMD_PAUSE, .consume = 1 }, 0, 1, 0, 0);

    /* A queued Android interface change must neither run here nor abort
     * genuine retries. Two smaller sizes, then two timeouts at the new max. */
    check((struct scenario){ .command = OC_CMD_STATS, .failures = 2, .timeouts = 2 },
          MTU - 2, 5, 3, 2);
    check((struct scenario){ .unrelated = BURST }, MTU, 1, BURST + 1, 0);
    check((struct scenario){ .failures = MTU }, 0, MTU - 576 + 1, 0, MTU - 576 + 1);
    puts("DTLS probe cancellation and retry checks passed");
    return 0;
}
