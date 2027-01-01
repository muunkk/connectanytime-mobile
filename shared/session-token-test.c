/* Parse dummy login replies and track the XML buffer separately from the cookie. */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>

static xmlChar *pending;
static int released, fail_content, fail_cookie;

static xmlChar *tracked_content(const xmlNode *node)
{
    assert(!pending);
    return pending = fail_content ? NULL : xmlNodeGetContent(node);
}

static void release(void *ptr)
{
    if (ptr && ptr == pending) {
        pending = NULL;
        released++;
    }
    xmlFree(ptr);
}

static int add_cookie(struct openconnect_info *vpn, const char *name, const char *value, int replace)
{
    assert(value && (const xmlChar *)value == pending);
    return fail_cookie ? -ENOMEM : http_add_cookie(vpn, name, value, replace);
}

#define xmlNodeGetContent tracked_content
#undef xmlFree
#define xmlFree release
#define http_add_cookie add_cookie
#include "auth.c"

static void quiet(void *ctx, int level, const char *fmt, ...) {}

int main(void)
{
    struct openconnect_info *vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    struct oc_auth_form *form = NULL;
    char login[] = "<config-auth><auth id='success'/><session-token>one</session-token></config-auth>";
    char replace[] = "<config-auth><auth id='success'/><session-token>a&amp;b</session-token></config-auth>";
    char clear[] = "<config-auth><auth id='success'/><session-token/></config-auth>";
    assert(vpn);
    assert(!parse_xml_response(vpn, login, &form, NULL));
    assert(!pending && released == 1);
    assert(vpn->cookies && !strcmp(vpn->cookies->option, "webvpn"));
    assert(!strcmp(vpn->cookies->value, "one"));

    /* The parser has always ignored cookie insertion failures. */
    fail_cookie = 1;
    assert(!parse_xml_response(vpn, replace, &form, NULL));
    assert(!pending && released == 2 && !strcmp(vpn->cookies->value, "one"));
    fail_cookie = 0;
    assert(!parse_xml_response(vpn, replace, &form, NULL));
    assert(!pending && released == 3 && !vpn->cookies->next);
    assert(!strcmp(vpn->cookies->value, "a&b"));

    fail_content = 1;
    assert(parse_xml_response(vpn, clear, &form, NULL) == -ENOMEM);
    assert(!form && !strcmp(vpn->cookies->value, "a&b"));
    fail_content = 0;
    assert(!parse_xml_response(vpn, clear, &form, NULL));
    assert(!pending && released == 4 && !vpn->cookies);
    free_auth_form(form);
    openconnect_vpninfo_free(vpn);
    puts("Session token ownership passed");
    return 0;
}
