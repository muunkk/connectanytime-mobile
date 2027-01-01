/* Replay CONNECT replies in memory. Watch the field itself, since each
 * option also owns a separate copy of the same text. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>
#include <fcntl.h>

static char *watched;
static int released;

static void track_free(void *p)
{
    if (p && p == watched) {
        watched = NULL;
        released++;
    }
    free(p);
}

static int fake_open(struct openconnect_info *vpn);
#define openconnect_open_https fake_open
#define free track_free
#include "cstp.c"
#undef free
#undef openconnect_open_https

static int line, headers;

static int read_reply(struct openconnect_info *vpn, char *buf, size_t len)
{
    const char *reply = "";
    switch (line++) {
    case 0: reply = "HTTP/1.1 200 OK"; break;
    case 1: reply = "X-CSTP-Address: 192.0.2.1"; break;
    case 2: reply = "X-CSTP-MTU: 1400"; break;
    case 3:
        watched = vpn->dtls_cipher;
        if (headers) reply = "X-DTLS-CipherSuite: first";
        break;
    case 4:
        if (headers == 2) {
            assert(!watched);
            watched = vpn->dtls_cipher;
            reply = "X-DTLS12-CipherSuite: last";
        }
        break;
    }
    return snprintf(buf, len, "%s", reply);
}

static int send_request(struct openconnect_info *vpn, char *buf, size_t len)
{
    return (int)len;
}

static int fake_open(struct openconnect_info *vpn)
{
    line = 0;
    vpn->ssl_fd = open("/dev/null", O_RDWR);
    assert(vpn->ssl_fd >= 0);
    vpn->ssl_gets = read_reply;
    vpn->ssl_write = send_request;
    return 0;
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

int main(void)
{
    struct openconnect_info *vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    openconnect_set_hostname(vpn, "test.invalid");
    vpn->peer_addr = calloc(1, sizeof(struct sockaddr_in));
    vpn->peer_addr->sa_family = AF_INET;
    vpn->dtls_state = DTLS_DISABLED;
    vpn->no_external_auth = 1;
    http_add_cookie(vpn, "unused", "", 1);
    vpn->cookie = strdup("");

    headers = 1;
    assert(!cstp_connect(vpn));
    assert(!strcmp(vpn->dtls_cipher, "first") && !vpn->dtls12);
    headers = 2;
    assert(!ssl_reconnect(vpn));
    assert(released == 2 && !watched);
    assert(!strcmp(vpn->dtls_cipher, "last") && vpn->dtls12);
    headers = 0;
    assert(!ssl_reconnect(vpn));
    assert(released == 2 && watched == vpn->dtls_cipher);
    assert(!strcmp(vpn->dtls_cipher, "last") && vpn->dtls12);
    openconnect_vpninfo_free(vpn);
    return 0;
}
