#include <arpa/inet.h>

// Neither platform's resolver watches the command pipe. Give a worker only
// copies of the lookup arguments, never a session, callback or descriptor.
// A stop can then release the OpenConnect thread and free the entire session.
enum { DNS_WORKER_LIMIT = 4 };
static unsigned dns_workers;
static pthread_mutex_t dns_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t dns_changed = PTHREAD_COND_INITIALIZER;

struct dns_query {
    uint64_t network;
    char *node, *service;
    struct addrinfo hints, *result;
    int rc, syserr;
    bool done, abandoned; // protected by dns_lock, as is dns_workers
};

static void free_query(struct dns_query *q) {
    if (q->result) freeaddrinfo(q->result);
    free(q->node);
    free(q->service);
    free(q);
}

static void *dns_worker(void *arg) {
    struct dns_query *q = arg;
    pthread_detach(pthread_self());
    pthread_mutex_lock(&dns_lock);
    if (!q->abandoned) {
        pthread_mutex_unlock(&dns_lock);
        q->rc = lookup_on_network(q->network, q->node, q->service, &q->hints, &q->result);
        q->syserr = errno;
        if (q->rc) q->result = NULL; // Only a successful lookup returns an owned list.
        pthread_mutex_lock(&dns_lock);
    }
    if (q->abandoned) {
        pthread_mutex_unlock(&dns_lock);
        free_query(q);
        pthread_mutex_lock(&dns_lock);
    } else {
        q->done = true;
    }
    dns_workers--;
    pthread_cond_broadcast(&dns_changed);
    pthread_mutex_unlock(&dns_lock);
    return NULL;
}

static bool dns_stopped(ocb_session *s) {
    int state = __atomic_load_n(&s->login_state, __ATOMIC_SEQ_CST);
    return state == LOGIN_CANCELLED || state == LOGIN_TIMED_OUT;
}

// The app asked for a reconnect (see ocb_reconnect) after this attempt began, so this
// lookup may be stuck on a network that's gone. Drop it: OpenConnect ends the attempt as
// for any failed lookup, reads the command and starts again. Never during a login or
// rejoin, which have deadlines of their own.
static bool dns_superseded(ocb_session *s) {
    return s->running && __atomic_load_n(&s->reconnects, __ATOMIC_SEQ_CST) != s->reconnects_seen;
}

// Resolve on the caller's thread, as the bridge did before it had workers.
// A stop then takes effect when the resolver returns.
static int lookup_inline(ocb_session *s, uint64_t network, const char *node, const char *service,
                         const struct addrinfo *hints, struct addrinfo **res) {
    int rc = lookup_on_network(network, node, service, hints, res);
    if (!dns_stopped(s)) return rc;
    if (!rc && *res) freeaddrinfo(*res);
    *res = NULL;
    return OC_GAI_CANCELLED;
}

// OpenConnect passes a hostname, a numeric port and scalar hints. A stop is
// terminal even if OpenConnect asks again or has an address in its cache.
static int physical_getaddrinfo(void *priv, const char *node, const char *service,
                               const struct addrinfo *hints, struct addrinfo **res) {
    ocb_session *s = priv;
    *res = NULL;
    if (dns_stopped(s) || dns_superseded(s)) return OC_GAI_CANCELLED;
    uint64_t network;
    if (!current_network(&network)) return EAI_AGAIN;

    // Numeric-only requests can't stall, so they need no worker.
    // Don't force AI_NUMERICHOST on IPv4 pins: it disables NAT64 synthesis
    // on Apple platforms, so even a literal can need a real lookup.
    struct in6_addr literal;
    if ((hints->ai_flags & AI_NUMERICSERV) &&
        ((hints->ai_flags & AI_NUMERICHOST) || inet_pton(AF_INET6, node, &literal) == 1)) {
        struct addrinfo numeric = *hints;
        numeric.ai_flags |= AI_NUMERICHOST;
        return lookup_inline(s, network, node, service, &numeric, res);
    }

    struct dns_query *q = calloc(1, sizeof *q);
    if (!q) return EAI_MEMORY;
    q->network = network;
    q->node = strdup(node);
    q->service = strdup(service);
    q->hints.ai_flags = hints->ai_flags;
    q->hints.ai_family = hints->ai_family;
    q->hints.ai_socktype = hints->ai_socktype;
    q->hints.ai_protocol = hints->ai_protocol;
    if (!q->node || !q->service) {
        free_query(q);
        return EAI_MEMORY;
    }

    pthread_mutex_lock(&dns_lock);
    bool worker = dns_workers < DNS_WORKER_LIMIT;
    if (worker) {
        pthread_t thread;
        dns_workers++; // The worker can't finish before this lock is released.
        if (pthread_create(&thread, NULL, dns_worker, q)) {
            dns_workers--;
            pthread_cond_broadcast(&dns_changed);
            worker = false;
        }
    }
    if (!worker) {
        // Stopped lookups, perhaps on a network that's gone, hold every worker.
        // They mustn't fail this one: give up only its prompt stop.
        pthread_mutex_unlock(&dns_lock);
        free_query(q);
        return lookup_inline(s, network, node, service, hints, res);
    }
    // Make way for a reconnect only if its own lookup can have a worker. With all four
    // stuck, wait for the first to end: never later than waiting for this one.
    while (!q->done && !dns_stopped(s) && !(dns_superseded(s) && dns_workers < DNS_WORKER_LIMIT))
        pthread_cond_wait(&dns_changed, &dns_lock);
    if (!q->done) {
        q->abandoned = true; // Only the worker owns q from here on.
        pthread_mutex_unlock(&dns_lock);
        return OC_GAI_CANCELLED;
    }
    pthread_mutex_unlock(&dns_lock);

    int rc = dns_stopped(s) ? OC_GAI_CANCELLED : q->rc;
    int syserr = q->syserr;
    if (!rc) {
        *res = q->result;
        q->result = NULL;
    }
    free_query(q);
    if (rc == EAI_SYSTEM) errno = syserr;
    return rc;
}
