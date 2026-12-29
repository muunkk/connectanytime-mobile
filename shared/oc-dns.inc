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

// OpenConnect passes a hostname, a numeric port and scalar hints. A stop is
// terminal even if OpenConnect asks again or has an address in its cache.
static int physical_getaddrinfo(void *priv, const char *node, const char *service,
                               const struct addrinfo *hints, struct addrinfo **res) {
    ocb_session *s = priv;
    *res = NULL;
    if (dns_stopped(s)) return OC_GAI_CANCELLED;
    struct dns_query *q = calloc(1, sizeof *q);
    if (!q) return EAI_MEMORY;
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
    q->network = current_network();

    // A run of abandoned lookups must not grow without bound. Treat a full
    // set of workers like temporary resolver failure, never block inline.
    pthread_mutex_lock(&dns_lock);
    if (dns_workers == DNS_WORKER_LIMIT || dns_stopped(s)) {
        pthread_mutex_unlock(&dns_lock);
        free_query(q);
        return dns_stopped(s) ? OC_GAI_CANCELLED : EAI_AGAIN;
    }
    dns_workers++;
    pthread_mutex_unlock(&dns_lock);

    pthread_t thread;
    int err = pthread_create(&thread, NULL, dns_worker, q);
    pthread_mutex_lock(&dns_lock);
    if (err) {
        dns_workers--;
        pthread_mutex_unlock(&dns_lock);
        free_query(q);
        return dns_stopped(s) ? OC_GAI_CANCELLED : EAI_AGAIN;
    }
    while (!q->done && !dns_stopped(s))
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
