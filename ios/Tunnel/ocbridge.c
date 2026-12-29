#include "ocbridge.h"

#include <openconnect.h>
#include <Security/Security.h>
#include <errno.h>
#include <netdb.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

struct ocb_session {
    struct openconnect_info *vpn;
    int cmd_fd;
    char *user, *password, *second;
    char *server;
    ocb_log_fn log;
    ocb_event_fn event;
    void *ctx;
    bool answered_user, answered_password, answered_second;
    int login_state; // accessed atomically in shared/oc-login.inc
    char auth_error[512];
    char first_error[256]; // OpenConnect's first error in ocb_connect, to say why it failed
    char *connect_url;
    char *pin_name, *pin_ip; // resolve pin_name to pin_ip (see ocb_resume)
    // The server's name and the address the session was made on, which a rejoin pins.
    // Settled once, by ocb_connect or ocb_resume: a reconnect may be to another address,
    // and on an IPv6-only network to one that only works there (NAT64).
    char *made_name, *made_ip;
    char limits_logged[6][64]; // the session limits last logged, in log_server_limits' order
    // What ocb_resume needs to rejoin the session, copied on the thread that's running
    // OpenConnect: a reconnect replaces the cookie there (openconnect-strap-cookie.patch)
    // while ocb_session_saved reads on another.
    pthread_mutex_t saved_lock;
    ocb_saved saved;
    ocb_save_fn save;
    bool running; // in ocb_run's mainloop; only touched on its thread
};

static void reconnected_cb(void *priv);
static void session_changed_cb(void *priv);
static void snapshot_saved(ocb_session *s);
static void settle_address(ocb_session *s);
static char *dup_or_null(const char *v);
static void wipe_free(char *p);

static void log_server_limits(ocb_session *s);
static int physical_getaddrinfo(void *priv, const char *node, const char *service,
                                const struct addrinfo *hints, struct addrinfo **res) {
    (void)priv;
    return getaddrinfo(node, service, hints, res);
}

#include "../../shared/oc-login.inc"

// The server's limits on the session (how long it may last, sit idle, or wait for
// the phone to come back), from the CONNECT reply's headers, which OpenConnect keeps
// as the session's options. Only these: other options can hold the session cookie.
// (It also reports the headers as progress, but at DEBUG, which stays off.)
static void log_server_limits(struct ocb_session *s) {
    static const char *limits[] = { "X-CSTP-Lease-Duration", "X-CSTP-Session-Timeout",
        "X-CSTP-Session-Timeout-Remaining", "X-CSTP-Idle-Timeout",
        "X-CSTP-Disconnected-Timeout", "X-CSTP-Session-Timeout-Alert-Interval", NULL };
    static const char split[] = "X-CSTP-Split-";
    const struct oc_vpn_option *opt = NULL;
    if (openconnect_get_ip_info(s->vpn, NULL, &opt, NULL)) return;
    // Only the ones that changed since they were last logged, so reconnects through
    // the night don't push older lines out of the Activity log.
    for (; opt; opt = opt->next) {
        // OpenConnect keeps one option per split route. None can be a session limit.
        if (!opt->option || !opt->value || !strncmp(opt->option, split, sizeof split - 1)) continue;
        for (int i = 0; limits[i]; i++)
            if (!strcasecmp(opt->option, limits[i]) && strcmp(s->limits_logged[i], opt->value)) {
                snprintf(s->limits_logged[i], sizeof s->limits_logged[i], "%s", opt->value);
                logf_(s, PRG_INFO, "Server limit %s: %s", opt->option + 7, opt->value);
            }
    }
}

// OpenSSL on iOS has no CA store, so OpenConnect asks us. Verify the server's
// chain and hostname with the iOS trust store instead of blindly accepting.
static int validate_cert_cb(void *priv, const char *reason) {
    struct ocb_session *s = priv;
    struct oc_cert *chain = NULL;
    int n = openconnect_get_peer_cert_chain(s->vpn, &chain);
    if (n <= 0) return 1;

    CFMutableArrayRef certs = CFArrayCreateMutable(NULL, n, &kCFTypeArrayCallBacks);
    for (int i = 0; certs && i < n; i++) {
        CFDataRef der = CFDataCreate(NULL, chain[i].der_data, chain[i].der_len);
        SecCertificateRef c = der ? SecCertificateCreateWithData(NULL, der) : NULL;
        if (c) { CFArrayAppendValue(certs, c); CFRelease(c); }
        if (der) CFRelease(der);
    }
    openconnect_free_peer_cert_chain(s->vpn, chain);

    // get_hostname() can return the resolved IP; the certificate is issued to the DNS name.
    const char *hostname = openconnect_get_dnsname(s->vpn);
    CFStringRef host = hostname && *hostname
        ? CFStringCreateWithCString(NULL, hostname, kCFStringEncodingUTF8) : NULL;
    SecPolicyRef policy = host ? SecPolicyCreateSSL(true, host) : NULL;
    SecTrustRef trust = NULL;
    CFErrorRef trustError = NULL;
    OSStatus created = certs && host && policy && CFArrayGetCount(certs) > 0
        ? SecTrustCreateWithCertificates(certs, policy, &trust) : errSecParam;
    bool ok = created == errSecSuccess && SecTrustEvaluateWithError(trust, &trustError);
    char why[160] = "";
    if (trustError) {
        CFStringRef d = CFErrorCopyDescription(trustError);
        if (d) { CFStringGetCString(d, why, sizeof why, kCFStringEncodingUTF8); CFRelease(d); }
        CFRelease(trustError);
    }
    if (trust) CFRelease(trust);
    if (policy) CFRelease(policy);
    if (host) CFRelease(host);

    if (ok) logf_(s, PRG_INFO, "Server certificate verified by iOS");
    else {
        logf_(s, PRG_ERR, "Server certificate rejected (%s)", reason ? reason : "untrusted");
        snprintf(s->auth_error, sizeof s->auth_error,
                 "The server's certificate isn't trusted (%d certs from %d, host %s, status %d). %s",
                 (int)(certs ? CFArrayGetCount(certs) : 0), n, hostname ? hostname : "?", (int)created, why);
    }
    if (certs) CFRelease(certs);
    return ok ? 0 : 1;
}

ocb_session *ocb_new(const char *server, const char *user, const char *password,
                     const char *second_password, ocb_log_fn log,
                     ocb_event_fn event, void *ctx) {
    pthread_once(&ssl_once, init_ssl);

    struct ocb_session *s = calloc(1, sizeof *s);
    if (!s) return NULL;
    s->cmd_fd = -1;
    pthread_mutex_init(&s->saved_lock, NULL);
    s->server = strdup(server);
    s->user = strdup(user);
    s->password = strdup(password);
    s->second = strdup(second_password);
    if (!s->server || !s->user || !s->password || !s->second) { ocb_free(s); return NULL; }
    s->log = log;
    s->event = event;
    s->ctx = ctx;
    s->vpn = openconnect_vpninfo_new(NULL, validate_cert_cb, NULL, auth_form_cb, progress_cb, s);
    if (!s->vpn) { ocb_free(s); return NULL; }
    openconnect_set_loglevel(s->vpn, PRG_INFO);
    openconnect_set_reported_os(s->vpn, "apple-ios");
    openconnect_set_reconnected_handler(s->vpn, reconnected_cb);
    openconnect_set_session_changed_handler(s->vpn, session_changed_cb);
    s->cmd_fd = openconnect_setup_cmd_pipe(s->vpn);
    if (s->cmd_fd < 0) { ocb_free(s); return NULL; }
    return s;
}

int ocb_connect(ocb_session *s, char *err, size_t errlen) {
    int result = login_and_connect(s, err, errlen);
    if (result) return result;
    settle_address(s);
    connected(s);
    return 0;
}

int ocb_resume(ocb_session *s, const char *url, const char *cookie, const char *dnsname,
               const char *ip, char *err, size_t errlen) {
    if (openconnect_parse_url(s->vpn, url) || openconnect_set_cookie(s->vpn, cookie)) {
        snprintf(err, errlen, "Invalid saved session.");
        return OCB_SESSION_ENDED;
    }
    // Saved again as they came: this connection may be to another of the server's addresses.
    s->made_name = dup_or_null(dnsname);
    s->made_ip = dup_or_null(ip);
    int result = rejoin(s, dnsname, ip, err, errlen);
    if (result) return result;
    settle_address(s);
    connected(s);
    return 0;
}

static char *dup_or_null(const char *v) { return v && *v ? strdup(v) : NULL; }

// The session is up on this connection: unless ocb_resume was given them, its name and
// address are the ones to rejoin it on.
static void settle_address(ocb_session *s) {
    if (!s->made_name) s->made_name = dup_or_null(openconnect_get_dnsname(s->vpn));
    // The address connected to, despite the name.
    if (!s->made_ip) s->made_ip = dup_or_null(openconnect_get_hostname(s->vpn));
}

// Copies what ocb_resume needs out of OpenConnect. Only on the thread that's running
// it: after ocb_connect or ocb_resume, whenever OpenConnect says the session's keys
// changed (session_changed_cb), in reconnected_cb, and when ocb_run ends.
static void snapshot_saved(ocb_session *s) {
    // openconnect_get_connect_url appends to its buffer on every call; ask once.
    if (!s->connect_url) s->connect_url = dup_or_null(openconnect_get_connect_url(s->vpn));
    const char *cookie = openconnect_get_cookie(s->vpn); // with the key the server last accepted
    // The key a CONNECT presented without an answer, if there is one: the server may hold it.
    char *candidate = openconnect_strap_candidate_cookie(s->vpn);
    // None for a cookie with a STRAP key means it couldn't be copied (out of memory):
    // OpenConnect holds one whenever the cookie carries one.
    static const char strap[] = "openconnect_strapkey=";
    bool copied = candidate || !cookie || strncmp(cookie, strap, sizeof(strap) - 1);
    if (candidate && (!cookie || !strcmp(candidate, cookie))) { wipe_free(candidate); candidate = NULL; }
    // Until they're settled (a login's first CONNECT), where OpenConnect is now.
    const char *dnsname = s->made_name ? s->made_name : openconnect_get_dnsname(s->vpn);
    const char *ip = s->made_ip ? s->made_ip : openconnect_get_hostname(s->vpn);
    ocb_saved next = {
        .url = dup_or_null(s->connect_url),
        .cookie = dup_or_null(cookie),
        .dnsname = dup_or_null(dnsname),
        .ip = dup_or_null(ip),
        .candidate = candidate,
    };
    // dup_or_null gives NULL for an empty string too. The address pin counts: without
    // it, a rejoin can go to another gateway.
    copied = copied && (next.url || !s->connect_url || !*s->connect_url)
        && (next.cookie || !cookie || !*cookie)
        && (next.dnsname || !dnsname || !*dnsname) && (next.ip || !ip || !*ip);
    pthread_mutex_lock(&s->saved_lock);
    // A snapshot missing what couldn't be copied would replace one that can rejoin:
    // keep that one, unless there's none yet.
    bool keep = !copied && s->saved.cookie;
    ocb_saved old = keep ? next : s->saved;
    if (!keep) s->saved = next;
    pthread_mutex_unlock(&s->saved_lock);
    ocb_saved_free(&old);
}

// On the thread that's running OpenConnect: a CONNECT is about to present a new key (the
// request waits for this to return), or has got its 200 and the cookie carries the key
// the server took (openconnect-strap-cookie.patch).
static void session_changed_cb(void *priv) {
    struct ocb_session *s = priv;
    snapshot_saved(s);
    // Only with the tunnel up. ocb_connect and ocb_resume leave saving to their caller,
    // once they've returned: a login whose session didn't open isn't one to rejoin.
    if (s->running && s->save) s->save(s->ctx, s);
}

void ocb_set_save_handler(ocb_session *s, ocb_save_fn save) { s->save = save; }

int ocb_session_saved(ocb_session *s, ocb_saved *out) {
    memset(out, 0, sizeof *out);
    pthread_mutex_lock(&s->saved_lock);
    const char *from[] = { s->saved.url, s->saved.cookie, s->saved.dnsname, s->saved.ip, s->saved.candidate };
    char **to[] = { &out->url, &out->cookie, &out->dnsname, &out->ip, &out->candidate };
    bool ok = from[0] && from[1]; // nothing to rejoin without the address and the cookie
    for (size_t i = 0; ok && i < sizeof from / sizeof *from; i++)
        ok = !from[i] || (*to[i] = strdup(from[i])) != NULL;
    pthread_mutex_unlock(&s->saved_lock);
    if (!ok) ocb_saved_free(out);
    return ok ? 0 : -1;
}

void ocb_saved_free(ocb_saved *saved) {
    wipe_free(saved->url);
    wipe_free(saved->cookie);
    wipe_free(saved->dnsname);
    wipe_free(saved->ip);
    wipe_free(saved->candidate);
    memset(saved, 0, sizeof *saved);
}

static char *join_routes(struct oc_split_include *list) {
    size_t len = 0;
    for (struct oc_split_include *r = list; r; r = r->next) len += strlen(r->route) + 1;
    if (!len) return NULL;
    char *out = calloc(1, len + 1), *p = out;
    if (!out) return NULL;
    for (struct oc_split_include *r = list; r; r = r->next) {
        p = stpcpy(p, r->route);
        *p++ = '\n';
    }
    *p = '\0';
    return out;
}

static char *config_key(const ocb_config *c);

int ocb_get_config(ocb_session *s, ocb_config *out) {
    const struct oc_ip_info *ip = NULL;
    memset(out, 0, sizeof *out);
    if (openconnect_get_ip_info(s->vpn, &ip, NULL, NULL) || !ip || !ip->addr) return -1;
    out->addr = dup_or_null(ip->addr);
    out->netmask = dup_or_null(ip->netmask ? ip->netmask : "255.255.255.255");
    out->addr6 = dup_or_null(ip->netmask6 ? ip->netmask6 : NULL);
    for (int i = 0; i < 3; i++) out->dns[i] = dup_or_null(ip->dns[i]);
    out->domain = dup_or_null(ip->domain);
    out->gateway = dup_or_null(ip->gateway_addr);
    out->split_includes = join_routes(ip->split_includes);
    out->split_excludes = join_routes(ip->split_excludes);
    out->split_dns = join_routes(ip->split_dns);
    out->mtu = ip->mtu;
    out->key = config_key(out);
    // A list that couldn't be copied mustn't read as an empty one: with no split
    // includes the tunnel takes everything.
    if (!out->key || (ip->split_includes && !out->split_includes) ||
        (ip->split_excludes && !out->split_excludes) || (ip->split_dns && !out->split_dns)) {
        ocb_config_free(out);
        return -1;
    }
    return 0;
}

/// Everything the tunnel settings are built from, to tell whether they changed.
static char *config_key(const ocb_config *c) {
    const char *parts[] = { c->addr, c->netmask, c->addr6, c->dns[0], c->dns[1], c->dns[2],
                            c->domain, c->gateway, c->split_includes, c->split_excludes, c->split_dns };
    enum { n = sizeof parts / sizeof *parts };
    size_t sizes[n], len = 16;
    for (size_t i = 0; i < n; i++) {
        sizes[i] = parts[i] ? strlen(parts[i]) : 0;
        len += sizes[i] + 1;
    }
    char *key = calloc(1, len), *p = key;
    if (!key) return NULL;
    for (size_t i = 0; i < n; i++) {
        if (sizes[i]) memcpy(p, parts[i], sizes[i]);
        p += sizes[i];
        *p++ = '|';
    }
    sprintf(p, "%d", c->mtu);
    return key;
}

// Runs on ocb_run's thread, after OpenConnect reconnected with the session cookie.
// Hands over the server's settings: it may have assigned a new address.
static void reconnected_cb(void *priv) {
    struct ocb_session *s = priv;
    logf_(s, PRG_INFO, "Reconnected with the existing session");
    snapshot_saved(s); // the server has a new key for the session, now in the cookie
    log_server_limits(s); // they change: e.g. how much of the session's time is left
    ocb_config cfg;
    bool ok = ocb_get_config(s, &cfg) == 0 && cfg.key;
    if (s->event) s->event(s->ctx, OCB_RECONNECTED, ok ? &cfg : NULL);
    ocb_config_free(&cfg);
}

void ocb_config_free(ocb_config *c) {
    free(c->addr); free(c->netmask); free(c->addr6);
    for (int i = 0; i < 3; i++) free(c->dns[i]);
    free(c->domain); free(c->gateway);
    free(c->split_includes); free(c->split_excludes); free(c->split_dns);
    free(c->key);
    memset(c, 0, sizeof *c);
}

int ocb_run(ocb_session *s, int tun_fd, int reconnect_timeout) {
    if (openconnect_setup_tun_fd(s->vpn, tun_fd)) return -1;
    int ret;
    s->running = true; // from here on, session_changed_cb has the session saved
    // Only a pause makes the mainloop return 0 (it closes its connections first).
    // Calling it again reconnects with the session cookie: no new login or Duo push.
    while ((ret = openconnect_mainloop(s->vpn, reconnect_timeout, RECONNECT_INTERVAL_MIN)) == 0) {}
    s->running = false;
    // Its last reconnect may have got the server's 200 (so the server holds a new key)
    // and then failed, or sent a new key and heard nothing back: keep both to save.
    // (Already saved as each happened; this is what the caller reads once more.)
    snapshot_saved(s);
    return ret;
}

static void wipe_free(char *p) {
    if (!p) return;
    memset_s(p, strlen(p), 0, strlen(p));
    free(p);
}

void ocb_free(ocb_session *s) {
    if (!s) return;
    if (s->vpn) openconnect_vpninfo_free(s->vpn);
    wipe_free(s->password);
    wipe_free(s->second);
    free(s->user);
    free(s->server);
    free(s->connect_url);
    free(s->pin_name);
    free(s->pin_ip);
    free(s->made_name);
    free(s->made_ip);
    ocb_saved_free(&s->saved);
    pthread_mutex_destroy(&s->saved_lock);
    free(s);
}

// iOS doesn't ship these kernel-control declarations (sys/kern_control.h).
#define OCB_AF_SYSTEM 32
#define OCB_CTLIOCGINFO 0xc0644e03UL
struct ocb_ctl_info { uint32_t ctl_id; char ctl_name[96]; };
struct ocb_sockaddr_ctl {
    uint8_t sc_len, sc_family;
    uint16_t ss_sysaddr;
    uint32_t sc_id, sc_unit, sc_reserved[5];
};

int ocb_find_utun_fd(void) {
    struct ocb_ctl_info info = {0};
    strlcpy(info.ctl_name, "com.apple.net.utun_control", sizeof info.ctl_name);
    for (int fd = 0; fd <= 1024; fd++) {
        struct ocb_sockaddr_ctl addr = {0};
        socklen_t len = sizeof addr;
        if (getpeername(fd, (struct sockaddr *)&addr, &len) != 0 || addr.sc_family != OCB_AF_SYSTEM) continue;
        if (info.ctl_id == 0 && ioctl(fd, OCB_CTLIOCGINFO, &info) != 0) continue;
        if (addr.sc_id == info.ctl_id) return fd;
    }
    return -1;
}
