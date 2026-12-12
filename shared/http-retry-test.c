/* Exercise OpenConnect's HTTP loop on an already-open connection. Count actual
 * writes: the progress line is printed before the write retry loop. No network. */
#include <config.h>
#include "openconnect-internal.h"

static int connected, writes, fail_write, failure;
#undef openconnect_https_connected
#define openconnect_https_connected(v) connected
#define openconnect_close_https(v, final) ((void)(connected = 0))
#define openconnect_open_https(v) (connected = 1, 0)
#include "http.c"

static int send_request(struct openconnect_info *vpn, char *buf, size_t len)
{
    writes++;
    return fail_write ? failure : (int)len;
}

static int lose_response(struct openconnect_info *vpn, char *buf, size_t len)
{
    return failure;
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
    const struct { const char *method; int error, expected_writes; } cases[] = {
        { "POST", -EIO, 1 }, { "GET", -EIO, 2 }, { "GET", -EINTR, 1 },
    };
    for (size_t i = 0; i < sizeof cases / sizeof cases[0]; i++) {
        const char *method = cases[i].method;
        failure = cases[i].error;
        for (fail_write = 0; fail_write <= 1; fail_write++) {
            char *reply = NULL;
            connected = 1;
            writes = 0;
            int result = do_https_request(vpn, method,
                !strcmp(method, "POST") ? "application/x-www-form-urlencoded" : NULL, body, &reply, NULL, 0);
            free(reply);
            printf("%s, %s %s: %d writes\n", method, failure == -EINTR ? "cancelled" : "lost",
                   fail_write ? "write" : "reply", writes);
            if (result >= 0 || writes != cases[i].expected_writes) failed = 1;
        }
    }
    buf_free(body);
    openconnect_vpninfo_free(vpn);
    return failed;
}
