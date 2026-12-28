/* From either Vendor directory with the OpenConnect archive in src, run
 * bash -euc 'source ../../shared/host-tests.sh; run_test patched ../../shared/patches/packet-cache-test.c -fsanitize=address,undefined'
 */
#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>

static void quiet(void *ctx, int level, const char *fmt, ...) {}

static struct pkt *take(struct openconnect_info *vpn, int size)
{
    struct pkt *p = alloc_pkt(vpn, size);
    assert(p && p->alloc_len >= sizeof(*p) + size);
    p->data[size - 1] = 1;
    return p;
}

int main(void)
{
    struct openconnect_info *vpn = openconnect_vpninfo_new(NULL, NULL, NULL, NULL, quiet, NULL);
    assert(vpn);
    vpn->max_qlen = 1;
    struct pkt_q *pool = &vpn->free_queue;
    struct pkt *small = take(vpn, 1400);
    struct pkt *large = take(vpn, 16384);
    free_pkt(vpn, large);
    free_pkt(vpn, small);

    /* A miss leaves both buffers cached. The next large read can reuse one. */
    vpn->cstp_pkt = take(vpn, 16384);
    assert(pool->count == 2);
    struct pkt *read = take(vpn, 16384);
    assert(read == large);
    queue_packet(&vpn->incoming_queue, read);

    /* A singleton miss must leave the tail usable. */
    struct pkt *extra = take(vpn, 16384);
    assert(pool->count == 1 && pool->head == small && pool->tail == &small->next);
    vpn->tun_pkt = take(vpn, 1400);
    assert(vpn->tun_pkt == small && !pool->count && pool->tail == &pool->head);

    struct pkt *a = take(vpn, 1400);
    struct pkt *b = take(vpn, 1400);
    free_pkt(vpn, a);
    free_pkt(vpn, b);
    free_pkt(vpn, extra);
    assert(pool->count == 2 && pool->head == b && b->next == a && !a->next);
    openconnect_vpninfo_free(vpn);
    return 0;
}
