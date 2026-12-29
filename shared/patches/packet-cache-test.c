/* Both platforms run this through shared/host-tests.sh. */
#include <config.h>
#include <stdlib.h>
static int allocations, out_of_memory;
static void *test_malloc(size_t size)
{
    if (out_of_memory)
        return NULL;
    allocations++;
    return malloc(size);
}
#define malloc(size) test_malloc(size)
#include "openconnect-internal.h"
#undef malloc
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
    vpn->max_qlen = 2;
    struct pkt_q *pool = &vpn->free_queue;
    struct pkt *a = take(vpn, 1400), *b = take(vpn, 1400), *c = take(vpn, 1400);
    struct pkt *large = take(vpn, 16384);

    /* The large packet stays behind the small ones, whichever is freed last. */
    free_pkt(vpn, a);
    free_pkt(vpn, b);
    free_pkt(vpn, large);
    free_pkt(vpn, c);
    assert(pool->count == 4 && pool->head == c && c->next == b && b->next == a);
    assert(a->next == large && pool->tail == &large->next);

    /* Any packet that fits is reused, even when malloc would fail. */
    allocations = 0;
    out_of_memory = 1;
    assert(take(vpn, 16384) == large);
    assert(pool->count == 3 && pool->tail == &a->next && !a->next);

    /* A failed allocation leaves the undersized packets usable. */
    assert(!alloc_pkt(vpn, 16384));
    assert(pool->count == 3 && pool->head == c && c->next == b && b->next == a);
    assert(pool->tail == &a->next && !a->next);
    assert(take(vpn, 1400) == c && take(vpn, 1400) == b && take(vpn, 1400) == a);
    assert(!pool->count && !pool->head && pool->tail == &pool->head);
    assert(!allocations);
    out_of_memory = 0;

    /* The queue keeps its limit. Leave packets everywhere for teardown. */
    vpn->max_qlen = 1;
    free_pkt(vpn, large);
    free_pkt(vpn, a);
    free_pkt(vpn, b);
    assert(pool->count == 2 && pool->head == a && a->next == large);
    vpn->tun_pkt = take(vpn, 1400);
    assert(vpn->tun_pkt == a);
    queue_packet(&vpn->incoming_queue, c);
    vpn->cstp_pkt = take(vpn, 16384);
    assert(vpn->cstp_pkt == large && !pool->count && pool->tail == &pool->head);
    free_pkt(vpn, take(vpn, 1400));
    openconnect_vpninfo_free(vpn);
    return 0;
}
