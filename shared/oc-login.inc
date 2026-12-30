// Private implementation shared by the two OpenConnect bridges. Each defines
// its own ocb_session and certificate verifier before creating the client.
enum { LOGIN_IDLE, LOGIN_SENDING_SECRETS, LOGIN_TIMED_OUT, LOGIN_CANCELLED };

#include "oc-dns.inc"

static pthread_once_t ssl_once = PTHREAD_ONCE_INIT;
static void init_ssl(void) {
    // A reset socket must return EPIPE, not kill the VPN process.
    signal(SIGPIPE, SIG_IGN);
    openconnect_init_ssl();
}

static void logf_(struct ocb_session *s, int level, const char *fmt, ...) {
    if (!s->log) return;
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    size_t n = strlen(buf);
    while (n && (buf[n - 1] == '\n' || buf[n - 1] == '\r')) buf[--n] = 0;
    if (n) s->log(s->ctx, level, buf);
}

// OpenConnect progress. Capped at PRG_INFO: DEBUG/TRACE dump HTTP bodies,
// which include the submitted password.
static void progress_cb(void *priv, int level, const char *fmt, ...) {
    struct ocb_session *s = priv;
    // OpenConnect has no reconnect callbacks, so watch its messages: our patch logs
    // each attempt; a dead peer or a failed attempt's sleep mark a dropped connection.
    // (Built without NLS, so the format strings are the English originals.)
    if (s->event && !strcmp(fmt, "Reconnecting to the server\n"))
        s->event(s->ctx, OCB_ATTEMPT, NULL);
    else if (s->event && (!strncmp(fmt, "CSTP Dead Peer Detection detected dead peer", 43) ||
                          !strncmp(fmt, "sleep %ds", 9)))
        s->event(s->ctx, OCB_RECONNECTING, NULL);
    if (level > PRG_INFO) return;
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    if (level == PRG_ERR && !s->first_error[0]) {
        snprintf(s->first_error, sizeof s->first_error, "%s", buf);
        size_t n = strlen(s->first_error);
        while (n && (s->first_error[n - 1] == '\n' || s->first_error[n - 1] == '\r')) s->first_error[--n] = 0;
    }
    logf_(s, level, "%s", buf);
}

// Answer each field at most once, even if the server repeats the form.
static int auth_form_cb(void *priv, struct oc_auth_form *form) {
    struct ocb_session *s = priv;
    if (form->error) logf_(s, PRG_ERR, "Server: %s", form->error);

    for (struct oc_form_opt *opt = form->opts; opt; opt = opt->next) {
        if (opt->flags & OC_FORM_OPT_IGNORE) continue;
        if (opt->type == OC_FORM_OPT_HIDDEN || opt->type == OC_FORM_OPT_SELECT) continue; // keep server defaults

        const char *value = NULL;
        bool *answered = NULL;
        const char *what = opt->name ? opt->name : "?";
        if (opt->type == OC_FORM_OPT_TEXT && opt->name && !strcmp(opt->name, "username")) {
            value = s->user; answered = &s->answered_user;
        } else if (opt->type == OC_FORM_OPT_PASSWORD && opt->name &&
                   !strcmp(opt->name, "secondary_password")) {
            value = s->second; answered = &s->answered_second;
        } else if (opt->type == OC_FORM_OPT_PASSWORD && opt->name && !strcmp(opt->name, "password")) {
            value = s->password; answered = &s->answered_password;
        }

        if (!value) {
            snprintf(s->auth_error, sizeof s->auth_error, "The server asked for an unexpected field (%s).", what);
            return OC_FORM_RESULT_CANCELLED;
        }
        if (*answered) {
            snprintf(s->auth_error, sizeof s->auth_error, "%s",
                     form->error && *form->error ? form->error : "Check your NetID and password.");
            return OC_FORM_RESULT_CANCELLED;
        }
        if (opt->type == OC_FORM_OPT_PASSWORD) {
            // About to send the password or the Duo answer: claim the login, unless the
            // deadline already aborted it, in which case send nothing.
            int idle = LOGIN_IDLE;
            if (!__atomic_compare_exchange_n(&s->login_state, &idle, LOGIN_SENDING_SECRETS, false,
                                             __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST) &&
                idle != LOGIN_SENDING_SECRETS)
                return OC_FORM_RESULT_CANCELLED;
        }
        if (openconnect_set_option_value(opt, value)) {
            snprintf(s->auth_error, sizeof s->auth_error, "Couldn't prepare the login.");
            return OC_FORM_RESULT_CANCELLED;
        }
        *answered = true;
        logf_(s, PRG_INFO, "Answered %s", what);
        if (answered == &s->answered_second) logf_(s, PRG_INFO, "Waiting for Duo approval…");
    }
    return OC_FORM_RESULT_OK;
}

static int login_and_connect(ocb_session *s, char *err, size_t errlen) {
    if (openconnect_parse_url(s->vpn, s->server)) {
        snprintf(err, errlen, "Invalid server address.");
        return -1;
    }
    s->first_error[0] = 0;
    if (openconnect_obtain_cookie(s->vpn)) {
        if (s->auth_error[0]) {
            snprintf(err, errlen, "%s", s->auth_error);
            return -1;
        }
        // Nothing secret sent yet, so no Duo push and nothing to lock the account:
        // the network didn't get us to the login form. Safe to try again.
        int state = __atomic_load_n(&s->login_state, __ATOMIC_SEQ_CST);
        if (state == LOGIN_TIMED_OUT) {
            snprintf(err, errlen, "Couldn't reach the VPN server on this network (no answer in 20 s).");
            return OCB_UNREACHABLE;
        }
        if (state == LOGIN_IDLE) {
            snprintf(err, errlen, "Couldn't reach the VPN server on this network%s%s%s",
                     s->first_error[0] ? " (" : "", s->first_error, s->first_error[0] ? ")." : ".");
            return OCB_UNREACHABLE;
        }
        snprintf(err, errlen, "Login failed or was cancelled%s%s%s",
                 s->first_error[0] ? " (" : "", s->first_error, s->first_error[0] ? ")." : ".");
        return -1;
    }
    if (openconnect_make_cstp_connection(s->vpn)) {
        snprintf(err, errlen, "Logged in, but couldn't open the VPN session.");
        return -1;
    }
    return 0;
}

static void send_command(ocb_session *s, char command) {
    if (!s || s->cmd_fd < 0) return;
    while (write(s->cmd_fd, &command, 1) < 0 && errno == EINTR) {}
    if (command == OC_CMD_CANCEL || command == OC_CMD_DETACH || command == OC_CMD_PAUSE) {
        pthread_mutex_lock(&dns_lock);
        pthread_cond_broadcast(&dns_changed);
        pthread_mutex_unlock(&dns_lock);
    }
}

void ocb_reconnect(ocb_session *s) {
    // Count it before sending it: a lookup dropped for it always finds the command.
    if (s) __atomic_add_fetch(&s->reconnects, 1, __ATOMIC_SEQ_CST);
    send_command(s, OC_CMD_PAUSE);
}

// Only a pause makes the mainloop return 0 (it closes its connections first).
// Calling it again reconnects with the session cookie: no new login or Duo push.
static int run_mainloop(ocb_session *s, int reconnect_timeout) {
    int ret;
    s->running = true;
    do {
        // Lookups from here on start after these requests, so only a newer one drops them.
        s->reconnects_seen = __atomic_load_n(&s->reconnects, __ATOMIC_SEQ_CST);
        ret = openconnect_mainloop(s->vpn, reconnect_timeout, RECONNECT_INTERVAL_MIN);
    } while (ret == 0);
    s->running = false;
    return ret;
}

// A stop can also come between the password and a separate Duo form.
// Unlike the short deadline it must never make the login retryable.
void ocb_cancel(ocb_session *s) {
    if (!s) return;
    __atomic_store_n(&s->login_state, LOGIN_CANCELLED, __ATOMIC_SEQ_CST);
    send_command(s, OC_CMD_CANCEL);
}

void ocb_detach(ocb_session *s) {
    if (!s) return;
    __atomic_store_n(&s->login_state, LOGIN_CANCELLED, __ATOMIC_SEQ_CST);
    send_command(s, OC_CMD_DETACH);
}

bool ocb_cancel_unless_answered(ocb_session *s) {
    if (!s) return false;
    int state = LOGIN_IDLE;
    if (!__atomic_compare_exchange_n(&s->login_state, &state, LOGIN_TIMED_OUT, false,
                                      __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST))
        return state == LOGIN_TIMED_OUT;
    send_command(s, OC_CMD_CANCEL);
    return true;
}

// A successful login and a rejoin both produce a new session key.
static void connected(ocb_session *s) {
    snapshot_saved(s);
    log_server_limits(s);
    // As openconnect's own client does: otherwise every reconnect retries DTLS.
    if (openconnect_setup_dtls(s->vpn, 60)) {
        logf_(s, PRG_INFO, "DTLS unavailable; using TLS only");
        openconnect_disable_dtls(s->vpn);
    }
}

// Like openconnect's --resolve: send the server's name to the address the session
// was made on, so a round-robin DNS answer can't hand the cookie to another server.
// The normal answers follow, in case the pinned address can't be reached from this
// network (the list is tried in order, as openconnect's own --resolve merges them).
// The pin goes first only if this network's answers include it: one from another
// network, e.g. a NAT64 address from cellular, can hang on Wi-Fi past the watchdog.
static int pinned_getaddrinfo(void *priv, const char *node, const char *service,
                              const struct addrinfo *hints, struct addrinfo **res) {
    struct ocb_session *s = priv;
    if (!node || !s->pin_name || !s->pin_ip || strcasecmp(node, s->pin_name))
        return physical_getaddrinfo(priv, node, service, hints, res);

    struct addrinfo *pinned = NULL, *normal = NULL;
    if (physical_getaddrinfo(priv, s->pin_ip, service, hints, &pinned) || !pinned)
        return physical_getaddrinfo(priv, node, service, hints, res);
    int rc = physical_getaddrinfo(priv, node, service, hints, &normal);
    if (rc == OC_GAI_CANCELLED) {
        freeaddrinfo(pinned);
        *res = NULL;
        return rc;
    }
    if (rc || !normal) {
        *res = pinned;
        return 0;
    }

    bool usable = false;
    for (struct addrinfo *a = normal; a && !usable; a = a->ai_next)
        usable = a->ai_addrlen == pinned->ai_addrlen && !memcmp(a->ai_addr, pinned->ai_addr, a->ai_addrlen);
    *res = usable ? pinned : normal;
    struct addrinfo *tail = *res;
    while (tail->ai_next) tail = tail->ai_next;
    tail->ai_next = usable ? normal : pinned;
    return 0;
}

static int rejoin(ocb_session *s, const char *dnsname, const char *ip, char *err, size_t errlen) {
    if (dnsname && *dnsname && ip && *ip) {
        size_t n = strlen(ip);
        bool bracketed = n > 2 && ip[0] == '[' && ip[n - 1] == ']'; // IPv6 as in a URL
        s->pin_name = strdup(dnsname);
        s->pin_ip = bracketed ? strndup(ip + 1, n - 2) : strdup(ip);
        openconnect_override_getaddrinfo(s->vpn, pinned_getaddrinfo);
    }
    int ret = openconnect_make_cstp_connection(s->vpn);
    if (ret) {
        // The server answers 401 to a session it has ended (EPERM); anything else
        // is a failure to reach it.
        snprintf(err, errlen, ret == -EPERM ? "The VPN session has ended."
                                             : "Couldn't reach the VPN server.");
        return ret == -EPERM ? OCB_SESSION_ENDED : -1;
    }
    return 0;
}
