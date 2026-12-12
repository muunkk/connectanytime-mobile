/* Exercise OpenConnect's HTTP loop on an already-open connection. Count actual
 * writes: the progress line is printed before the write retry loop. No network. */
#include <config.h>
#include "openconnect-internal.h"

static int connected, writes, fail_write;
#undef openconnect_https_connected
#define openconnect_https_connected(v) connected
#define openconnect_close_https(v, final) ((void)(connected = 0))
#define openconnect_open_https(v) (connected = 1, 0)
#include "http.c"

static int send_request(struct openconnect_info *vpn, char *buf, size_t len)
{
    writes++;
    return fail_write ? -EIO : (int)len;
}

static int lose_response(struct openconnect_info *vpn, char *buf, size_t len)
{
    return -EIO;
}

static void quiet(void *ctx, int level, const char *fmt, ...) {}

int main(void)
{
    struct openconnect_info *vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    openconnect_set_hostname(vpn, strdup("test.invalid"));
    vpn->ssl_write = send_request;
    vpn->ssl_read = lose_response;
    vpn->ssl_gets = lose_response;
    struct oc_text_buf *body = buf_alloc();
    buf_append(body, "test");
    int failed = 0;
    for (int post = 0; post <= 1; post++) {
        for (fail_write = 0; fail_write <= 1; fail_write++) {
            char *reply = NULL;
            connected = 1;
            writes = 0;
            int result = do_https_request(vpn, post ? "POST" : "GET",
                post ? "application/x-www-form-urlencoded" : NULL, body, &reply, NULL, 0);
            free(reply);
            printf("%s, lost %s: %d writes\n", post ? "POST" : "GET",
                   fail_write ? "write" : "reply", writes);
            if (result >= 0 || writes != (post ? 1 : 2)) failed = 1;
        }
    }
    buf_free(body);
    openconnect_vpninfo_free(vpn);
    return failed;
}
