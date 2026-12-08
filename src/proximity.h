/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Proximity filter (fw 1.6.2+): turns the raw RSSI of each accepted beacon into
 * a steady signal level and a zone (blue / green / red).
 *
 * RSSI is a noisy measurement: a body, a desk or multipath fading can knock a
 * single packet 20 dB down (and a lucky reflection can push one up).  A plain
 * mean follows every such outlier, so the filter uses the MEDIAN of the samples
 * from the last PROX_WINDOW_MS instead: up to half the window can be glitches
 * without moving the result, yet a real change of distance shows up once more
 * than half the window agrees (about PROX_WINDOW_MS / 2).
 *
 * The window is bounded by TIME, not just by count, so a sample from a minute
 * ago can never vote on where the phone is now.
 *
 * Plain C with no Zephyr dependencies so it is unit-tested on the host
 * (tests/host/proximity_test.c).
 */
#ifndef PROXIMITY_H_
#define PROXIMITY_H_

#include <stdbool.h>
#include <stdint.h>

/* Samples older than this are dropped. */
#define PROX_WINDOW_MS    3000
/* Ring size: ~3 s of beacons at the phone's 100 ms advertising interval. */
#define PROX_MAX_SAMPLES  32
/* Samples needed in the window before the zone may ENTER green, so one strong
 * packet can't open the green zone.  Leaving green is never held back (it has
 * the lock grace instead): doubt always resolves towards "locked". */
#define PROX_MIN_SAMPLES  3
/* Zone hysteresis (dB): a guard band so a level hovering on a threshold doesn't
 * flip-flop between zones (which would otherwise re-lock the PC repeatedly). */
#define PROX_HYSTERESIS   4

typedef enum {
	STATE_BLUE = 0,   /* not seen */
	STATE_GREEN,      /* close: the button types */
	STATE_RED,        /* seen, but too far */
} beacon_state_t;

struct prox_filter {
	int64_t t_ms[PROX_MAX_SAMPLES];
	int8_t  rssi[PROX_MAX_SAMPLES];
	uint8_t head;    /* next write index */
	uint8_t count;   /* valid samples, oldest at head - count */
};

void prox_reset(struct prox_filter *f);

/* Add a sample taken at now_ms (monotonic), drop the ones that have aged out of
 * the window, and return the median of what is left.  With an even number of
 * samples the weaker of the two middle values is used (errs towards "farther"). */
int8_t prox_add(struct prox_filter *f, int64_t now_ms, int8_t rssi);

/* Samples currently in the window (as of the last prox_add). */
uint8_t prox_count(const struct prox_filter *f);

/* Zone for a filtered level.
 *   prev         - the zone until now
 *   lock_pending - a lock grace is running, i.e. the zone was green moments ago:
 *                  it is treated as still green for the hysteresis and the
 *                  sample-count rule, so a brief dip can recover
 *   samples      - prox_count() for this level
 * Thresholds are in dBm; green_th must be above blue_th. */
beacon_state_t prox_zone(beacon_state_t prev, bool lock_pending, int8_t level,
			 uint8_t samples, int8_t green_th, int8_t blue_th);

#endif /* PROXIMITY_H_ */
