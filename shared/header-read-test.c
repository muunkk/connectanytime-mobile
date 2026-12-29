/* Exercise the static readers with real TLS records and no network. */
#include <assert.h>
#include <unistd.h>
#include <openssl/ssl.h>

static int reads, peeks;
#define SSL_read(...) (reads++, SSL_read(__VA_ARGS__))
#define SSL_peek(...) (peeks++, SSL_peek(__VA_ARGS__))
#include "openssl.c"
#undef SSL_read
#undef SSL_peek
#include "http.c"

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static SSL *connect_pair(struct openconnect_info *vpn)
{
	EVP_PKEY *key = EVP_EC_gen("P-256");
	X509 *cert = X509_new();
	X509_NAME *name = X509_get_subject_name(cert);
	SSL_CTX *server_ctx = SSL_CTX_new(TLS_server_method()), *client_ctx = SSL_CTX_new(TLS_client_method());
	SSL *server, *client;
	BIO *a, *b;

	ASN1_INTEGER_set(X509_get_serialNumber(cert), 1);
	X509_gmtime_adj(X509_getm_notBefore(cert), 0);
	X509_gmtime_adj(X509_getm_notAfter(cert), 3600);
	X509_set_pubkey(cert, key);
	X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, (const unsigned char *)"test", -1, -1, 0);
	X509_set_issuer_name(cert, name);
	X509_sign(cert, key, EVP_sha256());
	SSL_CTX_use_certificate(server_ctx, cert);
	SSL_CTX_use_PrivateKey(server_ctx, key);
	server = SSL_new(server_ctx);
	client = SSL_new(client_ctx);
	assert(BIO_new_bio_pair(&a, 0, &b, 512 * 1024));
	SSL_set_bio(client, a, a);
	SSL_set_bio(server, b, b);
	SSL_set_connect_state(client);
	SSL_set_accept_state(server);
	for (int i = 0; i < 20 && !(SSL_is_init_finished(client) && SSL_is_init_finished(server)); i++) {
		SSL_do_handshake(client);
		SSL_do_handshake(server);
	}
	assert(SSL_is_init_finished(client) && SSL_is_init_finished(server));
	EVP_PKEY_free(key);
	X509_free(cert);
	SSL_CTX_free(client_ctx);
	SSL_CTX_free(server_ctx);
	vpn->https_ssl = client;
	vpn->ssl_read = openconnect_openssl_read;
	vpn->ssl_gets = openconnect_openssl_gets;
	return server;
}

static void send_text(SSL *server, const char *text)
{
	int n = strlen(text);
	assert(SSL_write(server, text, n) == n);
}

static void routes(struct openconnect_info *vpn, SSL *server)
{
	char line[65536], expected[128];
	struct oc_text_buf *reply = buf_alloc();
	for (int i = 0; i < 4096; i++)
		buf_append(reply, "X-CSTP-Split-Exclude: 10.%d.%d.0/24\r\n", i / 256, i % 256);
	const char tail[] = "\r\nSTF\1\0\3\0\0\xff\n\0";
	buf_append_bytes(reply, tail, sizeof(tail) - 1);
	assert(!buf_error(reply));
	assert(SSL_write(server, reply->data, reply->pos) == reply->pos);
	buf_free(reply);
	reads = peeks = 0;
	for (int i = 0; i < 4096; i++) {
		int n = snprintf(expected, sizeof(expected), "X-CSTP-Split-Exclude: 10.%d.%d.0/24", i / 256, i % 256);
		assert(vpn->ssl_gets(vpn, line, sizeof(line)) == n);
		assert(!strcmp(line, expected));
	}
	assert(vpn->ssl_gets(vpn, line, sizeof(line)) == 0);
	/* Catch a return to one SSL call per byte on packed records. */
	assert(reads + peeks < 3 * 4096);
	assert(vpn->ssl_read(vpn, line, sizeof(line)) == sizeof(tail) - 3);
	assert(!memcmp(line, tail + 2, sizeof(tail) - 3));
}

static void boundaries(struct openconnect_info *vpn, SSL *server)
{
	char line[16], input[32];
	const int lengths[] = {14, 15, 16, 26};
	for (int i = 0; i < 4; i++) {
		int n = lengths[i];
		memset(input, 'a', n);
		strcpy(input + n, "\r\n");
		send_text(server, input);
		assert(vpn->ssl_gets(vpn, line, 1) == -EINVAL);
		assert(vpn->ssl_gets(vpn, line, sizeof(line)) == 15);
		assert(!memcmp(line, input, 15) && !line[15]);
		int rest = n > 15 ? n - 15 : 0;
		assert(vpn->ssl_gets(vpn, line, sizeof(line)) == rest);
		assert(!memcmp(line, input + 15, rest) && !line[rest]);
	}
	for (const char *p = "tiny\r\n"; *p; p++)
		assert(SSL_write(server, p, 1) == 1);
	assert(vpn->ssl_gets(vpn, line, sizeof(line)) == 4 && !strcmp(line, "tiny"));
	send_text(server, "ab\r");
	send_text(server, "\ncd\n");
	assert(vpn->ssl_gets(vpn, line, sizeof(line)) == 2 && !strcmp(line, "ab"));
	assert(vpn->ssl_gets(vpn, line, sizeof(line)) == 2 && !strcmp(line, "cd"));
}

static void headers(struct openconnect_info *vpn, SSL *server, int fragmented)
{
	const char *text = "HTTP/1.1 200 OK\r\nX: one\r\n two\n\tthree\r\nY: four\n\r\n<body>";
	if (fragmented) {
		for (; *text; text++)
			assert(SSL_write(server, text, 1) == 1);
	} else {
		send_text(server, text);
	}
	char next = 0, body[6];
	struct oc_text_buf *h = buf_alloc();
	assert(!read_http_header(vpn, &next, h, 0) && !next && !strcmp(h->data, "HTTP/1.1 200 OK"));
	assert(!read_http_header(vpn, &next, h, 1) && next == 'Y' && !strcmp(h->data, "X: one two\tthree"));
	assert(!read_http_header(vpn, &next, h, 1) && next == '\r' && !strcmp(h->data, "Y: four"));
	assert(!read_http_header(vpn, &next, h, 1) && !next && !h->pos);
	for (int i = 0; i < sizeof(body); i++)
		assert(vpn->ssl_read(vpn, body + i, 1) == 1);
	assert(!memcmp(body, "<body>", sizeof(body)));
	buf_free(h);
}

static void responses(struct openconnect_info *vpn, SSL *server)
{
	struct oc_text_buf *body = buf_alloc();
	char reply[1024];
	snprintf(reply, sizeof(reply),
		 "HTTP/1.1 200 OK\r\nX-Long: %0600d\r\nTransfer-Encoding: chunked\r\n\r\n"
		 "2\r\nab\r\n3\r\ncde\r\n0\r\n\r\n"
		 "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nxyz", 1);
	send_text(server, reply);
	reads = peeks = 0;
	assert(process_http_response(vpn, 0, NULL, body) == 200);
	assert(body->pos == 5 && !strcmp(body->data, "abcde"));
	assert(reads + peeks < 100);
	assert(process_http_response(vpn, 0, NULL, body) == 200);
	assert(body->pos == 3 && !strcmp(body->data, "xyz"));
	buf_free(body);
}

enum stop_at { CLOSE_NOTIFY, WANT_READ, WANT_WRITE };

static void interrupted(int http, enum stop_at stop)
{
	struct openconnect_info *vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
	SSL *server = connect_pair(vpn);
	char next = 0, line[32];
	struct oc_text_buf *h = buf_alloc();
	int idle[2];
	assert(!pipe(idle));
	int cancel = stop != CLOSE_NOTIFY;
	if (stop == WANT_WRITE) {
		/* A pending TLS 1.3 key update must write before the read.
		 * Fill the outgoing BIO to force WANT_WRITE. */
		BIO *out = SSL_get_wbio(vpn->https_ssl);
		char padding[1024] = {0};
		while (BIO_write(out, padding, sizeof(padding)) > 0) {}
		assert(BIO_should_retry(out));
		assert(SSL_key_update(vpn->https_ssl, SSL_KEY_UPDATE_REQUESTED) == 1);
		vpn->ssl_fd = idle[1];
	} else {
		/* Draining the partial record leaves WANT_READ or EOF. */
		send_text(server, "partial");
		vpn->ssl_fd = idle[0];
	}
	if (cancel) {
		int fd = openconnect_setup_cmd_pipe(vpn);
		char cmd = OC_CMD_CANCEL;
		assert(fd >= 0 && write(fd, &cmd, 1) == 1);
	} else {
		assert(SSL_shutdown(server) == 0);
	}
	if (http) {
		assert(read_http_header(vpn, &next, h, 1) == (cancel ? -EINTR : -EINVAL));
		if (stop != WANT_WRITE)
			assert(!strcmp(h->data, "partial"));
	} else {
		assert(vpn->ssl_gets(vpn, line, sizeof(line)) == (cancel ? -EINTR : 7));
		if (stop != WANT_WRITE)
			assert(!memcmp(line, "partial", 7));
		if (!cancel)
			assert(vpn->ssl_gets(vpn, line, sizeof(line)) == -EIO);
	}
	if (cancel) {
		assert(vpn->got_cancel_cmd);
		assert(stop == WANT_WRITE ? SSL_want_write(vpn->https_ssl) : SSL_want_read(vpn->https_ssl));
	}
	vpn->ssl_fd = -1;
	close(idle[0]);
	close(idle[1]);
	buf_free(h);
	SSL_free(server);
	openconnect_vpninfo_free(vpn);
}

int main(void)
{
	alarm(30);
	struct openconnect_info *vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
	SSL *server = connect_pair(vpn);
	routes(vpn, server);
	boundaries(vpn, server);
	headers(vpn, server, 0);
	headers(vpn, server, 1);
	responses(vpn, server);
	SSL_free(server);
	openconnect_vpninfo_free(vpn);
	for (int http = 0; http <= 1; http++)
		for (enum stop_at stop = CLOSE_NOTIFY; stop <= WANT_WRITE; stop++)
			interrupted(http, stop);
	puts("TLS header reads passed");
}
