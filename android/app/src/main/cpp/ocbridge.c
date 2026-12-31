#include "ocbridge.h"

#include <openconnect.h>
#include <pthread.h>
#include <android/multinetwork.h>
#include <errno.h>
#include <netdb.h>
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
    ocb_trust_fn trust;
    ocb_protect_fn protect;
    ocb_next_tun_fn next_tun;
    bool answered_user, answered_password, answered_second;
    int login_state; // accessed atomically in shared/oc-login.inc
    char auth_error[512];
    char first_error[256]; // OpenConnect's first error in ocb_connect, to say why it failed
    char *pin_name, *pin_ip; // resolve pin_name to pin_ip (see ocb_resume)
    // What ocb_resume needs (url, cookie, dnsname, ip, candidate cookie), copied on
    // OpenConnect's own thread: a reconnect replaces the cookie's STRAP key (see
    // openconnect-strap-cookie.patch) and may free the strings it came from.
    pthread_mutex_t saved_lock;
    char *saved[OCB_SAVED_COUNT];
    ocb_save_fn save;
    bool running;         // in ocb_run; this and the next only on its thread
    bool candidate_saved; // the caller has saved[]'s candidate on disk
};

static void reconnected_cb(void *priv);
static void stats_cb(void *priv, const struct oc_stats *stats);
static void strap_candidate_cb(void *priv);
static void snapshot_saved(ocb_session *s);
static void wipe_free(char *p);
static uint64_t physical_network;
void ocb_set_network(uint64_t handle) {
    __atomic_store_n(&physical_network, handle, __ATOMIC_SEQ_CST);
}
// Protecting transport sockets doesn't protect libc DNS. Resolve explicitly on
// the physical network too, or a rejoin could wait on DNS inside its own tunnel.
static int physical_getaddrinfo(void *priv, const char *node, const char *service,
                               const struct addrinfo *hints, struct addrinfo **res) {
    (void)priv;
    uint64_t network = __atomic_load_n(&physical_network, __ATOMIC_SEQ_CST);
    if (!network) { *res = NULL; return EAI_AGAIN; }
    return android_getaddrinfofornetwork(network, node, service, hints, res);
}

static void log_server_limits(ocb_session *s);

#include "../../../../../shared/oc-login.inc"

// Read only these session limits; other CSTP options may contain credentials.
static void log_server_limits(ocb_session *s) {
    const struct oc_ip_info *ip = NULL;
    const struct oc_vpn_option *opts = NULL;
    static const char *limits[] = { "X-CSTP-Lease-Duration", "X-CSTP-Session-Timeout",
        "X-CSTP-Session-Timeout-Remaining", "X-CSTP-Idle-Timeout",
        "X-CSTP-Disconnected-Timeout", "X-CSTP-Session-Timeout-Alert-Interval", NULL };
    if (openconnect_get_ip_info(s->vpn, &ip, &opts, NULL)) return;
    for (; opts; opts = opts->next)
        for (int i = 0; opts->option && opts->value && limits[i]; i++)
            if (!strcasecmp(opts->option, limits[i]))
                logf_(s, PRG_INFO, "Server limit %s: %s", opts->option + 7, opts->value);
}

static int validate_cert_cb(void *priv, const char *reason) {
    struct ocb_session *s = priv;
    struct oc_cert *chain = NULL;
    int n = openconnect_get_peer_cert_chain(s->vpn, &chain);
    if (n <= 0 || !s->trust) return 1;
    const unsigned char **der = calloc(n, sizeof *der);
    int *lengths = calloc(n, sizeof *lengths);
    if (!der || !lengths) { free(der); free(lengths); openconnect_free_peer_cert_chain(s->vpn, chain); return 1; }
    for (int i = 0; i < n; i++) { der[i] = chain[i].der_data; lengths[i] = chain[i].der_len; }
    int ok = s->trust(s->ctx, der, lengths, n, openconnect_get_dnsname(s->vpn));
    free(der); free(lengths);
    openconnect_free_peer_cert_chain(s->vpn, chain);
    if (ok) logf_(s, PRG_INFO, "Server certificate verified by Android");
    else {
        logf_(s, PRG_ERR, "Server certificate rejected");
        snprintf(s->auth_error, sizeof s->auth_error, "The server's certificate isn't trusted.");
    }
    (void)reason;
    return ok ? 0 : 1;
}

static void protect_cb(void *priv, int fd) {
    struct ocb_session *s = priv;
    s->protect(s->ctx, fd);
}

ocb_session *ocb_new(const char *server, const char *user, const char *password,
                     const char *second_password, ocb_log_fn log,
                     ocb_event_fn event, ocb_trust_fn trust, ocb_protect_fn protect,
                     ocb_next_tun_fn next_tun, void *ctx) {
    pthread_once(&ssl_once, init_ssl);

    struct ocb_session *s = calloc(1, sizeof *s);
    if (!s) return NULL;
    s->cmd_fd = -1;
    pthread_mutex_init(&s->saved_lock, NULL);
    s->next_tun = next_tun;
    s->server = strdup(server);
    s->user = strdup(user);
    s->password = strdup(password);
    s->second = strdup(second_password);
    if (!s->server || !s->user || !s->password || !s->second) { ocb_free(s); return NULL; }
    s->log = log;
    s->event = event;
    s->ctx = ctx;
    s->trust = trust;
    s->protect = protect;
    s->vpn = openconnect_vpninfo_new(NULL, validate_cert_cb, NULL, auth_form_cb, progress_cb, s);
    if (!s->vpn) { ocb_free(s); return NULL; }
    openconnect_override_getaddrinfo(s->vpn, physical_getaddrinfo);
    openconnect_set_protect_socket_handler(s->vpn, protect_cb);
    openconnect_set_loglevel(s->vpn, PRG_INFO);
    openconnect_set_reported_os(s->vpn, "android");
    openconnect_set_reconnected_handler(s->vpn, reconnected_cb);
    openconnect_set_strap_candidate_handler(s->vpn, strap_candidate_cb);
    openconnect_set_stats_handler(s->vpn, stats_cb); // only ocb_switch_tun asks for stats
    s->cmd_fd = openconnect_setup_cmd_pipe(s->vpn);
    if (s->cmd_fd < 0) { ocb_free(s); return NULL; }
    return s;
}

int ocb_connect(ocb_session *s, char *err, size_t errlen) {
    int result = login_and_connect(s, err, errlen);
    if (result) return result;
    connected(s);
    return 0;
}

int ocb_resume(ocb_session *s, const char *url, const char *cookie, const char *dnsname,
               const char *ip, char *err, size_t errlen) {
    if (openconnect_parse_url(s->vpn, url) || openconnect_set_cookie(s->vpn, cookie)) {
        snprintf(err, errlen, "Invalid saved session.");
        return OCB_SESSION_ENDED;
    }
    int result = rejoin(s, dnsname, ip, err, errlen);
    if (result) return result;
    connected(s);
    return 0;
}

static char *dup_or_empty(const char *v) { return strdup(v ? v : ""); }

// Only on the thread that owns s->vpn: after ocb_connect or ocb_resume, in
// strap_candidate_cb and reconnected_cb, and when ocb_run ends.
static void snapshot_saved(ocb_session *s) {
    const char *cookie = openconnect_get_cookie(s->vpn); // the key the server last accepted
    // The key a CONNECT presented without an answer, if it differs: the server may hold it.
    char *candidate = openconnect_strap_candidate_cookie(s->vpn);
    if (candidate && cookie && !strcmp(candidate, cookie)) { wipe_free(candidate); candidate = NULL; }
    char *next[OCB_SAVED_COUNT] = {
        // openconnect_get_connect_url appends to its buffer on every call; ask once.
        s->saved[0] ? NULL : dup_or_empty(openconnect_get_connect_url(s->vpn)),
        dup_or_empty(cookie),
        dup_or_empty(openconnect_get_dnsname(s->vpn)),
        dup_or_empty(openconnect_get_hostname(s->vpn)), // the address connected to, despite the name
        candidate ? candidate : strdup(""),
    };
    pthread_mutex_lock(&s->saved_lock);
    for (int i = 0; i < OCB_SAVED_COUNT; i++) {
        if (i == 0 && !next[0]) continue;
        char *old = s->saved[i];
        s->saved[i] = next[i];
        next[i] = old;
    }
    pthread_mutex_unlock(&s->saved_lock);
    for (int i = 0; i < OCB_SAVED_COUNT; i++) wipe_free(next[i]);
}

void ocb_set_save_handler(ocb_session *s, ocb_save_fn save) { s->save = save; }

// On ocb_run's thread, just before a CONNECT that presents a key the server hasn't
// accepted (openconnect-strap-cookie.patch). Retries present the same key, so once it's
// saved they don't wait again.
static void strap_candidate_cb(void *priv) {
    struct ocb_session *s = priv;
    // ocb_connect and ocb_resume leave saving to their caller, once they've returned.
    if (!s->running || !s->save) return;
    if (s->candidate_saved) {
        char *now = openconnect_strap_candidate_cookie(s->vpn);
        bool same = now && s->saved[4] && !strcmp(now, s->saved[4]); // only this thread writes saved
        wipe_free(now);
        if (same) return;
    }
    snapshot_saved(s);
    s->candidate_saved = s->save(s->ctx);
}

int ocb_session_saved(ocb_session *s, char *out[OCB_SAVED_COUNT]) {
    int ok = 1;
    pthread_mutex_lock(&s->saved_lock);
    for (int i = 0; i < OCB_SAVED_COUNT; i++) {
        out[i] = s->saved[i] ? strdup(s->saved[i]) : NULL;
        ok = ok && out[i];
    }
    pthread_mutex_unlock(&s->saved_lock);
    if (!ok) { ocb_saved_free(out); return -1; }
    return 0;
}

void ocb_saved_free(char *saved[OCB_SAVED_COUNT]) {
    for (int i = 0; i < OCB_SAVED_COUNT; i++) { wipe_free(saved[i]); saved[i] = NULL; }
}

static char *dup_or_null(const char *v) { return v && *v ? strdup(v) : NULL; }

static char *join_routes(struct oc_split_include *list) {
    size_t len = 0;
    for (struct oc_split_include *r = list; r; r = r->next) len += strlen(r->route) + 1;
    if (!len) return NULL;
    char *out = calloc(1, len + 1), *p = out;
    for (struct oc_split_include *r = list; r; r = r->next) p += sprintf(p, "%s\n", r->route);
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
    return 0;
}

/// Everything the tunnel settings are built from, to tell whether they changed.
static char *config_key(const ocb_config *c) {
    const char *parts[] = { c->addr, c->netmask, c->addr6, c->dns[0], c->dns[1], c->dns[2],
                            c->domain, c->gateway, c->split_includes, c->split_excludes, c->split_dns };
    size_t n = sizeof parts / sizeof *parts, len = 16;
    for (size_t i = 0; i < n; i++) len += (parts[i] ? strlen(parts[i]) : 0) + 1;
    char *key = calloc(1, len), *p = key;
    if (!key) return NULL;
    for (size_t i = 0; i < n; i++) p += sprintf(p, "%s|", parts[i] ? parts[i] : "");
    sprintf(p, "%d", c->mtu);
    return key;
}

// Runs on ocb_run's thread, after OpenConnect reconnected with the session cookie.
// Hands over the server's settings: it may have assigned a new address.
static void reconnected_cb(void *priv) {
    struct ocb_session *s = priv;
    logf_(s, PRG_INFO, "Reconnected with the existing session");
    snapshot_saved(s);
    log_server_limits(s);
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

// Runs on ocb_run's thread when ocb_switch_tun's command is read: between packets,
// never inside tun I/O, so OpenConnect can take the new fd without reconnecting.
// openconnect_setup_tun_fd unregisters the old fd before registering the new one,
// and never closes either (no vpnc_script): the caller closes the old one once we
// report OCB_TUN_SWITCHED.
static void stats_cb(void *priv, const struct oc_stats *stats) {
    (void)stats;
    struct ocb_session *s = priv;
    int fd = s->next_tun ? s->next_tun(s->ctx) : -1;
    if (fd < 0) return;
    if (openconnect_setup_tun_fd(s->vpn, fd)) {
        // It already dropped the old fd but can't use the new one. End this run (the
        // caller rejoins and closes both); don't report a switch that didn't happen.
        logf_(s, PRG_ERR, "Couldn't switch to the new VPN interface");
        ocb_detach(s);
        return;
    }
    if (s->event) s->event(s->ctx, OCB_TUN_SWITCHED, NULL);
}

int ocb_run(ocb_session *s, int tun_fd, int reconnect_timeout) {
    // OpenConnect 9.21 tun.c only closes a tun when vpnc_script is set;
    // library.c vpninfo_free does not close an externally supplied fd. We never
    // set a script: ParcelFileDescriptor owns this borrowed fd (and any that
    // stats_cb switches to) across rejoins.
    if (openconnect_setup_tun_fd(s->vpn, tun_fd)) return -EIO; // not -1: that's -EPERM, a 401
    int ret;
    s->running = true;
    // Only a pause makes the mainloop return 0 (it closes its connections first).
    // Calling it again reconnects with the session cookie: no new login or Duo push.
    while ((ret = openconnect_mainloop(s->vpn, reconnect_timeout, RECONNECT_INTERVAL_MIN)) == 0) {}
    s->running = false;
    // A reconnect may have got its 200 (so the server holds a new key) and then failed,
    // or sent a new key and heard nothing back: keep both for the caller to save.
    snapshot_saved(s);
    return ret;
}

void ocb_switch_tun(ocb_session *s) {
    send_command(s, OC_CMD_STATS);
}

// Bionic at API 29 has no explicit_bzero (memset_explicit starts at API 34).
// A volatile wipe cannot be optimized away, unlike a plain memset before free.
static __attribute__((noinline)) void explicit_bzero(void *ptr, size_t len) {
    volatile unsigned char *p = ptr;
    while (len--) *p++ = 0;
}

static void wipe_free(char *p) {
    if (!p) return;
    explicit_bzero(p, strlen(p));
    free(p);
}

void ocb_free(ocb_session *s) {
    if (!s) return;
    if (s->vpn) openconnect_vpninfo_free(s->vpn);
    wipe_free(s->password);
    wipe_free(s->second);
    free(s->user);
    free(s->server);
    free(s->pin_name);
    free(s->pin_ip);
    ocb_saved_free(s->saved);
    pthread_mutex_destroy(&s->saved_lock);
    free(s);
}

