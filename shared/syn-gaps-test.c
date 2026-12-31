/* Runs OpenConnect's real connect_https_socket() while the network loses the first SYNs. New
 * connections have to be tried between the kernel's own SYNs, only now and then, and nothing may
 * end sooner or later than the first connection would without them, unless one connects.
 *
 * Loopback loses nothing, so a lost SYN is a socket that never becomes writable. The clock runs
 * ten times as fast here. Each case is its own process, and they run at the same time. */
#include <config.h>
#include "openconnect-internal.h"
#include <arpa/inet.h>
#include <assert.h>
#include <dlfcn.h>
#include <math.h>
#include <pthread.h>
#include <sys/wait.h>

#define SPEED 10
enum { LOST, ANSWERS, REFUSED, NO_PROTECTION, UNREACHABLE };
static struct dial {
	int kind;
	double answers;		/* LOST: s after which it connects after all, */
	double fails;		/* or its connection is reset */
	double at;		/* when it was made, s after the first */
	int fd, port, family;
} dial[32];
static _Atomic int dials, fars, far_end[32];
static int protected, port[2], listener[2];
static _Atomic double began, skipped;
static double nap_at, nap;
static struct openconnect_info *vpn;

static double real_now(void)
{
	static __thread int (*real)(clockid_t, struct timespec *);
	struct timespec t;
	if (!real) real = dlsym(RTLD_NEXT, "clock_gettime");
	real(CLOCK_MONOTONIC, &t);
	return t.tv_sec + t.tv_nsec / 1e9;
}
static double now(void) { return real_now() * SPEED + skipped; }
static double since(void) { return now() - began; }

int clock_gettime(clockid_t clock, struct timespec *t)
{
	double at = now();
	(void)clock;
	t->tv_sec = (time_t)at;
	t->tv_nsec = (long)((at - (time_t)at) * 1e9);
	return 0;
}

/* What happens to the stand-in sockets by now. */
static void events(void)
{
	char sink[4096];
	for (int i = 0; i < dials; i++) {
		struct dial *d = &dial[i];
		if (d->answers && since() >= d->at + d->answers) {
			struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(port[0]), .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
			int fd = socket(AF_INET, SOCK_STREAM, 0);
			static int (*real)(int, const struct sockaddr *, socklen_t);
			if (!real) real = dlsym(RTLD_NEXT, "connect");
			d->answers = 0;
			if (fcntl(d->fd, F_GETFD) == -1) { close(fd); continue; }
			assert(!real(fd, (void *)&a, sizeof(a)) && !set_sock_nonblock(fd) && dup2(fd, d->fd) == d->fd);
			assert(!set_fd_cloexec(d->fd));
			close(fd);
		}
		if (d->fails && since() >= d->at + d->fails) {
			d->fails = 0;
			while (read(far_end[i], sink, sizeof(sink)) > 0) {}
			close(far_end[i]);
			far_end[i] = -1;
		}
	}
}

int pselect(int n, fd_set *r, fd_set *w, fd_set *e, const struct timespec *wait, const sigset_t *mask)
{
	static int (*real)(int, fd_set *, fd_set *, fd_set *, const struct timespec *, const sigset_t *);
	double until = wait ? now() + wait->tv_sec + wait->tv_nsec / 1e9 : 1e18;
	fd_set r0 = *r, w0 = *w;
	if (!real) real = dlsym(RTLD_NEXT, "pselect");
	(void)e; (void)mask;
	for (;;) {
		struct timespec tick = { 0, 2000000 };
		if (nap && since() >= nap_at) { skipped = skipped + nap; nap = 0; until += 1e-9; }
		events();
		*r = r0; *w = w0;
		int got = real(n, r, w, NULL, &tick, NULL);
		if (got || now() >= until) return got;
	}
}

/* Without the patch, OpenConnect waits here. */
int select(int n, fd_set *r, fd_set *w, fd_set *e, struct timeval *wait)
{
	struct timespec t = wait ? (struct timespec){ wait->tv_sec, wait->tv_usec * 1000 } : (struct timespec){ 0 };
	fd_set none;
	FD_ZERO(&none);
	if (e) FD_ZERO(e);
	return pselect(n, r ? r : &none, w ? w : &none, NULL, wait ? &t : NULL, NULL);
}

int connect(int fd, const struct sockaddr *addr, socklen_t len)
{
	static int (*real)(int, const struct sockaddr *, socklen_t);
	int i = dials, pair[2];
	struct dial *d = &dial[i];
	char fill[4096] = { 0 };

	if (!real) real = dlsym(RTLD_NEXT, "connect");
	assert(protected == i + 1);
	if (!i) began = now();
	d->at = since();
	d->fd = fd;
	d->family = addr->sa_family;
	d->port = ntohs(addr->sa_family == AF_INET6 ? ((struct sockaddr_in6 *)addr)->sin6_port : ((struct sockaddr_in *)addr)->sin_port);
	far_end[i] = -1;
	fars = dials = i + 1;
	if (d->kind == NO_PROTECTION) return real(fd, addr, len);
	if (d->kind == UNREACHABLE) { errno = ENETUNREACH; return -1; }
	if (d->kind == ANSWERS) return real(fd, addr, len);
	if (d->kind == REFUSED) {
		struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(port[1]), .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
		return real(fd, (void *)&a, sizeof(a));
	}
	assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair) && !set_sock_nonblock(pair[0]) && !set_sock_nonblock(pair[1]));
	while (write(pair[0], fill, sizeof(fill)) > 0) {}
	while (write(pair[0], fill, 1) > 0) {}
	assert(dup2(pair[0], fd) == fd && !set_fd_cloexec(fd) && !close(pair[0]));
	far_end[i] = pair[1];
	errno = EINPROGRESS;
	return -1;
}

/* Android puts a socket here that can't connect if it can't protect it from the VPN. */
static void protect(void *data, int fd)
{
	(void)data;
	assert(fcntl(fd, F_GETFD) & FD_CLOEXEC);
	if (dial[protected++].kind == NO_PROTECTION) {
		int inert = open("/dev/null", O_RDWR);
		assert(inert >= 0 && dup2(inert, fd) == fd);
		close(inert);
	}
}
static void quiet(void *data, int level, const char *fmt, ...) { (void)data; (void)level; (void)fmt; }

static int listen_on(int family, int *to)
{
	struct sockaddr_in a = { .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
	struct sockaddr_in6 b = { .sin6_family = AF_INET6, .sin6_addr = IN6ADDR_LOOPBACK_INIT };
	struct sockaddr *s = family == AF_INET ? (void *)&a : (void *)&b;
	socklen_t len = family == AF_INET ? sizeof(a) : sizeof(b);
	int fd = socket(family, SOCK_STREAM, 0);
	assert(!bind(fd, s, len) && !listen(fd, 16) && !getsockname(fd, s, &len));
	*to = ntohs(family == AF_INET ? a.sin_port : b.sin6_port);
	return fd;
}

/* Sockets still open on our side, not counting the test's own. */
static int left_open(void)
{
	int n = 0;
	for (int i = 0; i < fars; i++) {
		struct sockaddr_storage a;
		socklen_t len = sizeof(a);
		n += far_end[i] >= 0 && !getpeername(far_end[i], (void *)&a, &len);
	}
	return n;
}

static _Atomic double took;
static int go(void)
{
	double t = now();
	int fd = connect_https_socket(vpn);
	took = now() - t;
	return fd;
}
#define WANT(x) do { if (!(x)) { printf("line %d: %s (%.2f s, %d dials)\n", __LINE__, #x, took, dials); for (int i_ = 0; i_ < dials; i_++) printf(" %.1f", dial[i_].at); puts(""); exit(1); } } while (0)
#define ABOUT(t) (took > (t) - .1 && took < (t) + .7)
#define AT(i, t) (dial[i].at > (t) - .1 && dial[i].at < (t) + .7)
static int works(int fd)
{
	struct sockaddr_storage a;
	socklen_t len = sizeof(a);
	return fd >= 0 && !getpeername(fd, (void *)&a, &len) && a.ss_family != AF_UNIX && fcntl(fd, F_GETFD) & FD_CLOEXEC && fcntl(fd, F_GETFL) & O_NONBLOCK;
}

static void takes_over(void)
{
	dial[1].kind = ANSWERS;
	int fd = go();
	WANT(works(fd) && ABOUT(6) && dials == 2 && protected == 2 && !left_open());
	WANT(fd == dial[0].fd && fcntl(dial[1].fd, F_GETFD) == -1);
}
/* The first one gives up after 75 s here, as on iOS. */
static void schedule(void)
{
	static const double at[] = { 0, 6, 9, 13, 17, 23, 28, 45 };
	dial[0].fails = 75;
	WANT(go() < 0 && ABOUT(75) && dials == 8 && !left_open());
	for (int i = 0; i < 8; i++) WANT(AT(i, at[i]));
}
/* Each is closed again before the kernel would send its second SYN. */
static void *look(void *arg)
{
	(void)arg;
	while (dials < 2) usleep(200);
	while (since() < dial[1].at + .5) usleep(200);
	WANT(left_open() == 2);
	while (since() < dial[1].at + 1.4) usleep(200);
	WANT(left_open() == 1 && dials == 2);
	return NULL;
}
static void closes_in_time(void)
{
	pthread_t t;
	dial[0].answers = 8;
	pthread_create(&t, NULL, look, NULL);
	WANT(works(go()) && ABOUT(8));
	pthread_join(t, NULL);
}
static void quick(void) { dial[0].answers = 5; WANT(works(go()) && ABOUT(5) && dials == 1); }
static void first_wins(void) { dial[0].answers = 6.4; WANT(works(go()) && ABOUT(6.4) && dials == 2 && !left_open()); }
static void both(void)
{
	/* Both connect between two looks: the first is used, as it is. */
	dial[0].answers = 6.4; dial[1].answers = .4;
	int fd = go();
	WANT(works(fd) && ABOUT(6.4) && dials == 2 && fcntl(dial[1].fd, F_GETFD) == -1);
}
static void first_reset(void) { dial[0].fails = 6.4; WANT(go() < 0 && ABOUT(6.4) && dials == 2 && !left_open()); }
static void first_refused(void) { dial[0].kind = REFUSED; close(listener[1]); WANT(go() < 0 && took < .7 && dials == 1); }
static void first_unreachable(void) { dial[0].kind = UNREACHABLE; WANT(go() < 0 && took < .7 && dials == 1); }
static void first_unprotected(void) { dial[0].kind = NO_PROTECTION; WANT(go() < 0 && took < .7 && dials == 1); }
static void second_fails(void)
{
	close(listener[1]);
	dial[1].kind = REFUSED; dial[2].kind = UNREACHABLE; dial[3].kind = NO_PROTECTION; dial[4].kind = ANSWERS;
	WANT(works(go()) && ABOUT(17) && dials == 5 && !left_open());
	WANT(AT(1, 6) && AT(2, 9) && AT(3, 13));
}
static void after_a_nap(void)
{
	nap_at = 2; nap = 25;
	dial[0].fails = 50;
	WANT(go() < 0 && dials == 4 && !left_open());
	WANT(AT(1, 31) || dial[1].at < 31.7);
	WANT(AT(2, 45) || dial[2].at > dial[1].at + .8);
}
static void ipv6(void)
{
	char url[64];
	snprintf(url, sizeof(url), "https://[::1]:%d/", port[1]);
	assert(!openconnect_parse_url(vpn, url));
	dial[1].kind = ANSWERS;
	WANT(works(go()) && ABOUT(6) && dials == 2 && dial[1].family == AF_INET6 && dial[1].port == port[1]);
}
static int two_addresses(void *data, const char *host, const char *service, const struct addrinfo *hints, struct addrinfo **res)
{
	char other[8];
	struct addrinfo h = *hints;
	(void)data; (void)host;
	h.ai_flags = AI_NUMERICHOST;
	snprintf(other, sizeof(other), "%d", port[0] + 1);
	assert(!getaddrinfo("127.0.0.1", other, &h, res));
	return getaddrinfo("127.0.0.1", service, &h, &(*res)->ai_next);
}
static void addresses(void)
{
	char url[64];
	snprintf(url, sizeof(url), "https://vpn.invalid:%d/", port[0]);
	assert(!openconnect_parse_url(vpn, url));
	openconnect_override_getaddrinfo(vpn, two_addresses);
	dial[0].fails = 10; dial[3].kind = LOST; dial[4].kind = ANSWERS;
	WANT(works(go()) && ABOUT(16) && dials == 5);
	WANT(dial[0].port == port[0] + 1 && dial[1].port == port[0] + 1 && dial[2].port == port[0] + 1);
	WANT(dial[3].port == port[0] && AT(3, 10) && dial[4].port == port[0]);
}
static _Atomic int asked;
static void *proxy(void *arg)
{
	(void)arg;
	for (;;) {
		char data[1024];
		int fd = accept(listener[0], NULL, NULL), n = 0;
		while (n < 4 || memcmp(data + n - 4, "\r\n\r\n", 4)) { ssize_t k = read(fd, data + n, sizeof(data) - n); if (k <= 0) break; n += k; }
		if (n > 7 && !memcmp(data, "CONNECT", 7)) { asked++; assert(write(fd, "HTTP/1.1 200 OK\r\n\r\n", 19) == 19); }
	}
	return NULL;
}
static void through_a_proxy(void)
{
	pthread_t t;
	char url[64];
	snprintf(url, sizeof(url), "http://127.0.0.1:%d", port[0]);
	assert(!openconnect_parse_url(vpn, "https://vpn.invalid/") && !openconnect_set_http_proxy(vpn, url));
	pthread_create(&t, NULL, proxy, NULL);
	dial[1].kind = ANSWERS;
	WANT(works(go()) && ABOUT(6) && dials == 2 && asked == 1);
}
static struct { double at; char cmd; } order;
static void *say(void *arg)
{
	(void)arg;
	while (!dials || since() < order.at) usleep(200);
	assert(write(vpn->cmd_fd_write, &order.cmd, 1) == 1);
	return NULL;
}
static void stops(double at, char cmd, int want)
{
	pthread_t t;
	order.at = at; order.cmd = cmd;
	pthread_create(&t, NULL, say, NULL);
	WANT(go() < 0 && ABOUT(at) && dials == want && !left_open());
	pthread_join(t, NULL);
	WANT(cmd == OC_CMD_PAUSE ? vpn->got_pause_cmd : vpn->got_cancel_cmd);
}
static void cancel_early(void) { stops(3, OC_CMD_CANCEL, 1); }
static void cancel_with_two(void) { stops(6.4, OC_CMD_CANCEL, 2); }
static void pause_with_two(void) { stops(9.4, OC_CMD_PAUSE, 3); }
static void pause_between(void) { stops(11, OC_CMD_PAUSE, 3); }
static void statistics(void)
{
	pthread_t t;
	order.at = 5; order.cmd = OC_CMD_STATS;
	pthread_create(&t, NULL, say, NULL);
	dial[1].kind = ANSWERS;
	WANT(works(go()) && ABOUT(6) && dials == 2);
	pthread_join(t, NULL);
}

static const struct { const char *name; void (*run)(void); } cases[] = {
	{ "lost SYNs: a new connection takes the first one's place", takes_over },
	{ "seven tries in the first minute, and it ends when the first one does", schedule },
	{ "a try is closed before its SYN is repeated", closes_in_time },
	{ "after failed tries, the next one still works", second_fails },
	{ "one try after a nap, not all it missed", after_a_nap },
	{ "IPv6", ipv6 },
	{ "each of several addresses in turn, as before", addresses },
	{ "through a proxy, which is asked once", through_a_proxy },
	{ "a request for statistics doesn't start the wait again", statistics },
	{ "no try in the first 6 s", quick },
	{ "the first one connects during a try", first_wins },
	{ "both connect at once", both },
	{ "the first one is reset during a try: fails at once", first_reset },
	{ "the first one is refused: fails at once", first_refused },
	{ "the network is unreachable: fails at once", first_unreachable },
	{ "the first one can't be protected: fails at once", first_unprotected },
	{ "a cancel before any try", cancel_early },
	{ "a cancel during a try closes both", cancel_with_two },
	{ "a pause during a try closes both", pause_with_two },
	{ "a pause between tries", pause_between },
};

int main(void)
{
	enum { COUNT = sizeof(cases) / sizeof(*cases) };
	pid_t pids[COUNT];
	int failed = 0;

	setvbuf(stdout, NULL, _IONBF, 0);
	for (int i = 0; i < COUNT; i++)
		if (!(pids[i] = fork())) {
			char url[64];
			alarm(20);
			signal(SIGPIPE, SIG_IGN);
			listener[0] = listen_on(AF_INET, &port[0]);
			listener[1] = listen_on(cases[i].run == ipv6 ? AF_INET6 : AF_INET, &port[1]);
			vpn = openconnect_vpninfo_new("test", NULL, NULL, NULL, quiet, NULL);
			snprintf(url, sizeof(url), "https://127.0.0.1:%d/", port[0]);
			assert(vpn && !openconnect_parse_url(vpn, url) && openconnect_setup_cmd_pipe(vpn) >= 0);
			openconnect_set_protect_socket_handler(vpn, protect);
			cases[i].run();
			_exit(0);
		}
	for (int i = 0; i < COUNT; i++) {
		int status = 0;
		waitpid(pids[i], &status, 0);
		printf("%s %s\n", status ? "FAIL" : "ok  ", cases[i].name);
		failed += !!status;
	}
	if (failed) printf("syn-gaps-test: %d of %d failed\n", failed, COUNT);
	else printf("syn-gaps-test: all %d passed\n", COUNT);
	return !!failed;
}
