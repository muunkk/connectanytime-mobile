#include <config.h>
#include "openconnect-internal.h"
#include <assert.h>

/* Keep repeated scheduler calls in the same second, even on a busy host. */
static time_t now;

time_t time(time_t *out)
{
    if (out)
        *out = now;
    return now;
}

static void check_period(int period, int retry)
{
    struct keepalive_info ka = { .last_rx = 100, .dpd = period };
    int timeout = 60000;
    now = ka.last_rx;
    assert(keepalive_action(&ka, &timeout) == KA_NONE);
    assert(timeout == period * 1000);

    now += period;
    assert(keepalive_action(&ka, &timeout) == KA_DPD);
    timeout = 60000;
    assert(keepalive_action(&ka, &timeout) == KA_NONE);
    assert(timeout == retry * 1000);
    timeout = 50;
    assert(keepalive_action(&ka, &timeout) == KA_NONE && timeout == 50);

    /* A response in the probe's own second restarts the full interval. */
    struct keepalive_info answered = ka;
    answered.last_rx = now;
    timeout = 60000;
    assert(keepalive_action(&answered, &timeout) == KA_NONE);
    assert(timeout == period * 1000);

    now += retry;
    assert(keepalive_action(&ka, &timeout) == KA_DPD);
    now = ka.last_rx + 2 * period;
    assert(ka_stalled_action(&ka, &timeout) == KA_DPD_DEAD);
    assert(keepalive_action(&ka, &timeout) != KA_DPD_DEAD);
    now++;
    assert(keepalive_action(&ka, &timeout) == KA_DPD_DEAD);
}

int main(void)
{
    check_period(1, 1);
    check_period(2, 1);
    check_period(5, 2);
    check_period(30, 15);
    puts("DPD retry and peer deadlines passed");
    return 0;
}
