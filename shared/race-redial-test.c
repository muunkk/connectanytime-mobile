/* Runs OpenConnect's real openconnect_open_https() against TLS servers in this process while the
 * network loses what a new connection sends first. A second connection has to take over, but only
 * if the first one's ClientHello is lost, and no more than three times in ten minutes.
 *
 * Loopback loses nothing, so that is stood in for: a lost SYN is a socket that never becomes
 * writable, and a lost ClientHello is a server that never answers, with the kernel's count of
 * unacknowledged bytes made up. Each case is its own process, and they run at the same time,
 * because the waits are real. */
#include <config.h>
#include "openconnect-internal.h"
#include <arpa/inet.h>
#include <assert.h>
#include <dlfcn.h>
#include <netinet/tcp.h>
#include <openssl/evp.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <sys/wait.h>

/* LATE: answers in the end, but until then its ClientHello counts as lost. RESETS: the same,
 * except that it closes the connection instead. CLOSES: does that before any ClientHello.
 * LATE_WRONG_CERT: LATE, with the certificate WRONG_CERT has. ONLY_WRONG_CERT: sends no more
 * than that certificate. */
enum { ANSWERS, NO_SYN, LOST_HELLO, LATE, RESETS, CLOSES, WRONG_CERT, LATE_WRONG_CERT, ONLY_WRONG_CERT };
static int plan[16];		/* what happens to each connection in turn */
static int answer_after[16];	/* ms until its server answers */
static _Atomic int dials, hellos, protected, checked, ended;
static int port;
static SSL_CTX *good, *wrong;
static struct openconnect_info *vpn;
static _Atomic int lost_fd[1024];
static int waiting[16], waits;	/* the far ends of the sockets with a lost SYN */

static double now(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec + t.tv_nsec / 1e9;
}

int connect(int fd, const struct sockaddr *addr, socklen_t len)
{
	static int (*real)(int, const struct sockaddr *, socklen_t);
	struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(port), .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
	int kind = plan[dials++], pair[2];
	char fill[4096] = { 0 };

	(void)addr; (void)len;
	if (!real) real = dlsym(RTLD_NEXT, "connect");
	lost_fd[fd] = kind == LOST_HELLO || kind == LATE || kind == RESETS || kind == LATE_WRONG_CERT;
	if (kind != NO_SYN)
		return real(fd, (void *)&a, sizeof(a));
	assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair) && !set_sock_nonblock(pair[0]));
	while (write(pair[0], fill, sizeof(fill)) > 0) {}
	assert(dup2(pair[0], fd) == fd && !close(pair[0]));
	waiting[waits++] = pair[1];
	errno = EINPROGRESS;
	return -1;
}

int getsockopt(int fd, int level, int option, void *value, socklen_t *len)
{
	static int (*real)(int, int, int, void *, socklen_t *);
	if (!real) real = dlsym(RTLD_NEXT, "getsockopt");
	int ret = real(fd, level, option, value, len);
#ifdef TCP_CONNECTION_INFO
	if (!ret && level == IPPROTO_TCP && option == TCP_CONNECTION_INFO)
		((struct tcp_connection_info *)value)->tcpi_snd_sbbytes = lost_fd[fd] ? 1700 : 0;
#endif
	return ret;
}

static int listen_on(int *to, int backlog)
{
	struct sockaddr_in a = { .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
	socklen_t len = sizeof(a);
	int fd = socket(AF_INET, SOCK_STREAM, 0);
	assert(!bind(fd, (void *)&a, len) && !listen(fd, backlog) && !getsockname(fd, (void *)&a, &len));
	*to = ntohs(a.sin_port);
	return fd;
}

static SSL_CTX *server_ctx(const char *cn)
{
	EVP_PKEY *key = EVP_EC_gen("P-256");
	X509 *cert = X509_new();
	X509_NAME *name = X509_get_subject_name(cert);
	SSL_CTX *ctx = SSL_CTX_new(TLS_server_method());
	ASN1_INTEGER_set(X509_get_serialNumber(cert), 1);
	X509_gmtime_adj(X509_getm_notBefore(cert), 0);
	X509_gmtime_adj(X509_getm_notAfter(cert), 3600);
	X509_set_pubkey(cert, key);
	X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, (const void *)cn, -1, -1, 0);
	X509_set_issuer_name(cert, name);
	X509_sign(cert, key, EVP_sha256());
	assert(SSL_CTX_use_certificate(ctx, cert) == 1 && SSL_CTX_use_PrivateKey(ctx, key) == 1);
	return ctx;
}

struct client { int fd, kind, after; };

static void *serve(void *arg)
{
	struct client *c = arg;
	struct pollfd p = { c->fd, POLLIN, 0 };
	char byte;
	SSL *ssl;

	if (c->kind == CLOSES) { usleep(100000); ended++; close(c->fd); return NULL; }
	poll(&p, 1, -1);
	if (recv(c->fd, &byte, 1, MSG_PEEK) < 1) { ended++; close(c->fd); return NULL; }
	hellos++;
	usleep(c->after * 1000);
	if (c->kind == RESETS) {
		struct linger at_once = { 1, 0 };
		setsockopt(c->fd, SOL_SOCKET, SO_LINGER, &at_once, sizeof(at_once));
		close(c->fd);
		return NULL;
	}
	if (c->kind == LOST_HELLO) {
		char sink[4096];
		while (read(c->fd, sink, sizeof(sink)) > 0) {}
		ended++;
		close(c->fd);
		return NULL;
	}
	if (c->kind == ONLY_WRONG_CERT) {
		BIO *out = BIO_new(BIO_s_mem());
		unsigned char *data;
		char sink[4096];
		int len;
		ssl = SSL_new(wrong);
		SSL_set_max_proto_version(ssl, TLS1_2_VERSION);
		SSL_set_fd(ssl, c->fd);
		SSL_set0_wbio(ssl, out);
		fcntl(c->fd, F_SETFL, O_NONBLOCK);
		SSL_accept(ssl);
		BIO_get_mem_data(out, (char **)&data);
		len = 5 + data[3] * 256 + data[4];		/* the ServerHello's record */
		len += 5 + data[len + 3] * 256 + data[len + 4];	/* and the certificate's */
		assert(write(c->fd, data, len) == len);
		fcntl(c->fd, F_SETFL, 0);
		while (read(c->fd, sink, sizeof(sink)) > 0) {}
		SSL_free(ssl);
		close(c->fd);
		ended++;
		return NULL;
	}
	ssl = SSL_new(c->kind == WRONG_CERT || c->kind == LATE_WRONG_CERT ? wrong : good);
	SSL_set_fd(ssl, c->fd);
	SSL_accept(ssl);
	while (SSL_read(ssl, &byte, 1) > 0) {}
	SSL_free(ssl);
	close(c->fd);
	ended++;
	return NULL;
}

/* A connection is told apart by the order in which it arrives, which is the plan's order
 * without those that never get here. */
static void *accept_all(void *arg)
{
	int lfd = (int)(intptr_t)arg, at = 0;
	for (;;) {
		struct client *c = malloc(sizeof(*c));
		pthread_t t;
		c->fd = accept(lfd, NULL, NULL);
		while (plan[at] == NO_SYN) at++;
		c->kind = plan[at];
		c->after = answer_after[at++];
		pthread_create(&t, NULL, serve, c);
		pthread_detach(t);
	}
	return NULL;
}

static int check_cert(void *data, const char *reason)
{
	unsigned char *der = NULL;
	int len = openconnect_get_peer_cert_DER(vpn, &der), bad;
	(void)data; (void)reason;
	checked++;
	assert(len > 0);
	bad = memmem(der, len, "wrong", 5) != NULL;
	openconnect_free_cert_info(vpn, der);
	return bad ? -EINVAL : 0;
}
static void quiet(void *data, int level, const char *fmt, ...) { (void)data; (void)level; (void)fmt; }

/* The phone can pause this thread at any time: here, right after the second ClientHello went
 * out, so the reply is there before SSL_connect() looks for one. */
static int pauses;
static void pause_here(const SSL *ssl, int where, int ret)
{
	(void)ssl; (void)ret;
	if (where == SSL_CB_CONNECT_LOOP && pauses && pauses--) usleep(100000);
}
static void protect(void *data, int fd)
{
	(void)data; (void)fd;
	protected++;
	if (pauses && dials) SSL_CTX_set_info_callback(vpn->https_ctx, pause_here);
}


/* Sockets of this process: also those with a lost SYN, unless they were closed. */
static int open_fds(void)
{
	int n = 0;
	for (int i = 0; i < waits; i++) n += send(waiting[i], "", 1, 0) == 1;
	for (int fd = 0; fd < 1024; fd++) {
		struct sockaddr_storage a;
		socklen_t len = sizeof(a);
		if (!getsockname(fd, (void *)&a, &len) && a.ss_family == AF_INET) n++;
	}
	return n;
}

static void start(void)
{
	pthread_t t;
	int lfd;

	alarm(50);
	signal(SIGPIPE, SIG_IGN);
	good = server_ctx("good");
	wrong = server_ctx("wrong");
	lfd = listen_on(&port, 16);
	assert(!pthread_create(&t, NULL, accept_all, (void *)(intptr_t)lfd));
	vpn = openconnect_vpninfo_new("test", check_cert, NULL, NULL, quiet, NULL);
	assert(vpn && !openconnect_parse_url(vpn, "https://127.0.0.1/") && openconnect_setup_cmd_pipe(vpn) >= 0);
	openconnect_set_protect_socket_handler(vpn, protect);
}

static double took;
static int open_https(void)
{
	double began = now();
	int ret = openconnect_open_https(vpn);
	took = now() - began;
	return ret;
}

/* Whichever connection was used is the only one left: at most the server's end is still closing. */
static void only_one_left(int servers)
{
	usleep(200000);
	/* The listener, and both ends of the one in use. */
	if (ended != servers || open_fds() != 3) {
		printf("%d connections closed, not %d; %d sockets left\n", ended, servers, open_fds());
		exit(1);
	}
}

#define WANT(x) do { if (!(x)) { printf("line %d: %s (%.2f s, %d dials, %d hellos)\n", __LINE__, #x, took, dials, hellos); exit(1); } } while (0)

static void lost_syn(void)
{
	plan[0] = NO_SYN;
	WANT(!open_https() && took > 7.9 && took < 8.6 && dials == 2 && hellos == 1);
	WANT(protected == 2 && checked == 1);
	WANT(fcntl(vpn->ssl_fd, F_GETFD) & FD_CLOEXEC);
	only_one_left(0);
}
static void lost_syn_twice(void)
{
	plan[0] = plan[1] = NO_SYN;
	WANT(!open_https() && took > 15.9 && took < 16.8 && dials == 3 && hellos == 1 && protected == 3);
	only_one_left(0);
}
static void lost_hello(void)
{
	int before = open_fds();
	plan[0] = LOST_HELLO;
	WANT(!open_https() && took > 4.4 && took < 5.2 && dials == 2 && hellos == 2);
	WANT(protected == 2 && checked == 1);
	only_one_left(1);
	openconnect_close_https(vpn, 0);
	usleep(200000);
	WANT(open_fds() == before);
}
static void lost_hello_then_syn(void)
{
	plan[0] = LOST_HELLO; plan[1] = NO_SYN;
	WANT(!open_https() && took > 12.4 && took < 13.3 && dials == 3 && hellos == 2);
	only_one_left(1);
}
/* It has the ClientHello and takes its time: leave it alone. */
static void slow_server(void)
{
	answer_after[0] = 10000;
	WANT(!open_https() && took > 9.9 && dials == 1 && hellos == 1 && checked == 1);
}
static void first_answers_first(void)
{
	plan[0] = LATE; answer_after[0] = 6000; plan[1] = LOST_HELLO;
	WANT(!open_https() && took > 5.9 && took < 6.6 && dials == 2 && hellos == 2 && checked == 1);
	only_one_left(1);
}
static void second_fails(void)
{
	plan[0] = LATE; answer_after[0] = 7000; plan[1] = RESETS;
	WANT(!open_https() && took > 6.9 && took < 7.6 && dials == 2 && checked == 1);
}
static void second_closes_at_once(void)
{
	plan[0] = LATE; answer_after[0] = 11000; plan[1] = CLOSES;
	WANT(!open_https() && took > 10.9 && took < 11.6 && dials == 2 && hellos == 1);
	only_one_left(1);
}
static void first_fails(void)
{
	plan[0] = RESETS; answer_after[0] = 6000; answer_after[1] = 3000;
	WANT(!open_https() && took > 7.4 && took < 8.2 && dials == 2 && checked == 1);
}
static void wrong_certificate(void)
{
	plan[0] = LOST_HELLO; plan[1] = WRONG_CERT;
	WANT(open_https() && took < 5.2 && dials == 2 && checked == 1 && !vpn->https_ssl);
}
/* Then the server has nothing more to say until it's asked, but that connection works. */
static void answers_at_once(void)
{
	plan[0] = LOST_HELLO; pauses = 3;
	SSL_CTX_set_num_tickets(good, 0);
	WANT(!open_https() && took < 5.6 && dials == 2 && hellos == 2 && checked == 1);
	only_one_left(1);
}
/* OpenConnect takes a certificate it has seen before without checking it again. */
static void wrong_certificate_at_once(void)
{
	plan[0] = LATE_WRONG_CERT; answer_after[0] = 7000; plan[1] = ONLY_WRONG_CERT; pauses = 3;
	WANT(open_https() && took < 5.6 && dials == 2 && checked == 1 && !vpn->https_ssl);
}
static void *stop_later(void *arg)
{
	char cmd = OC_CMD_PAUSE;
	pthread_detach(pthread_self());
	usleep((int)(intptr_t)arg * 1000000);
	assert(write(vpn->cmd_fd_write, &cmd, 1) == 1);
	return NULL;
}

/* A network that swallows every ClientHello but answers each SYN: one try, then no more. */
static void swallows_all(void)
{
	for (int i = 0; i < 16; i++) plan[i] = LOST_HELLO;
	for (int i = 0; i < 2; i++) {
		pthread_t t;
		pthread_create(&t, NULL, stop_later, (void *)(intptr_t)(i ? 10 : 14));
		WANT(open_https());
		vpn->got_pause_cmd = 0;
	}
	WANT(dials == 3 && hellos == 3);
}
/* The fourth one in ten minutes has to wait. */
static void at_most_three(void)
{
	pthread_t t;
	for (int i = 0; i < 8; i += 2) plan[i] = LOST_HELLO;
	for (int i = 0; i < 3; i++) {
		WANT(!open_https() && took < 5.2);
		openconnect_close_https(vpn, 0);
	}
	WANT(dials == 6 && hellos == 6);
	pthread_create(&t, NULL, stop_later, (void *)(intptr_t)10);
	WANT(open_https() && dials == 7 && hellos == 7);
}
/* A stop closes both at once, whatever they wait for. A request for statistics doesn't count. */
static void stops(int first, int second, int after, int want)
{
	int before = open_fds();
	char stats = OC_CMD_STATS;
	pthread_t t;
	plan[0] = first; plan[1] = second;
	assert(write(vpn->cmd_fd_write, &stats, 1) == 1);
	pthread_create(&t, NULL, stop_later, (void *)(intptr_t)after);
	WANT(open_https() && took > after - .1 && took < after + .3 && dials == want && !vpn->https_ssl);
	usleep(200000);
	WANT(open_fds() == before);
}
static void stop_while_connecting(void) { stops(NO_SYN, NO_SYN, 9, 2); }
static void stop_while_dialling_again(void) { stops(LOST_HELLO, NO_SYN, 6, 2); }
static void stop_with_two_hellos(void) { stops(LOST_HELLO, LOST_HELLO, 6, 2); }

static const struct { const char *name; void (*run)(void); } cases[] = {
	{ "a lost SYN: a second connection takes over", lost_syn },
	{ "two lost SYNs: the third connection does", lost_syn_twice },
	{ "a lost ClientHello: a second connection takes over, and the first is closed", lost_hello },
	{ "a lost ClientHello and then a lost SYN", lost_hello_then_syn },
	{ "a slow server gets one ClientHello", slow_server },
	{ "the first connection wins if it answers first", first_answers_first },
	{ "the first connection still works if the second fails", second_fails },
	{ "a second connection that's closed at once isn't tried again at once", second_closes_at_once },
	{ "the second connection still works if the first fails", first_fails },
	{ "the second connection's certificate is checked too", wrong_certificate },
	{ "a reply that comes before the second ClientHello's call returns is used", answers_at_once },
	{ "and its wrong certificate doesn't get the first connection accepted", wrong_certificate_at_once },
	{ "a network that swallows every ClientHello gets one more, not one per attempt", swallows_all },
	{ "at most three in ten minutes", at_most_three },
	{ "a stop closes both while connecting", stop_while_connecting },
	{ "a stop closes both while the second connects", stop_while_dialling_again },
	{ "a stop closes both with two ClientHellos sent", stop_with_two_hellos },
};

int main(void)
{
	enum { COUNT = sizeof(cases) / sizeof(*cases) };
	pid_t pids[COUNT];
	int failed = 0;

	setvbuf(stdout, NULL, _IONBF, 0);
	for (int i = 0; i < COUNT; i++)
		if (!(pids[i] = fork())) {
			start();
			cases[i].run();
			_exit(0);
		}
	for (int i = 0; i < COUNT; i++) {
		int status = 0;
		waitpid(pids[i], &status, 0);
		printf("%s %s\n", status ? "FAIL" : "ok  ", cases[i].name);
		failed += !!status;
	}
	if (failed) printf("race-redial-test: %d of %d failed\n", failed, COUNT);
	else printf("race-redial-test: all %d passed\n", COUNT);
	return !!failed;
}
