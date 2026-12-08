/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Proximity filter: see proximity.h.
 */
#include "proximity.h"

void prox_reset(struct prox_filter *f)
{
	f->head = 0;
	f->count = 0;
}

uint8_t prox_count(const struct prox_filter *f)
{
	return f->count;
}

/* Ring index of the i-th oldest of the `count` samples before `head`. */
static uint8_t prox_index(uint8_t head, uint8_t count, uint8_t i)
{
	return (uint8_t)((head + PROX_MAX_SAMPLES - count + i) % PROX_MAX_SAMPLES);
}

int8_t prox_add(struct prox_filter *f, int64_t now_ms, int8_t rssi)
{
	uint8_t head = (uint8_t)(f->head % PROX_MAX_SAMPLES);
	uint8_t n = f->count;

	/* Store the sample; when the ring is full the oldest one is overwritten. */
	f->t_ms[head] = now_ms;
	f->rssi[head] = rssi;
	head = (uint8_t)((head + 1) % PROX_MAX_SAMPLES);
	if (n < PROX_MAX_SAMPLES) {
		n++;
	} else {
		n = PROX_MAX_SAMPLES;
	}

	/* Drop what has aged out.  Samples are in time order, so stop at the first
	 * one still inside the window (the new one always is, so n stays >= 1). */
	while (n > 1 && now_ms - f->t_ms[prox_index(head, n, 0)] > PROX_WINDOW_MS) {
		n--;
	}
	f->head = head;
	f->count = n;

	/* Median: insertion-sort a copy (at most PROX_MAX_SAMPLES bytes). */
	int8_t sorted[PROX_MAX_SAMPLES] = { rssi };

	for (uint8_t i = 0; i < n; i++) {
		int8_t v = f->rssi[prox_index(head, n, i)];
		uint8_t j = i;

		while (j > 0 && sorted[j - 1] > v) {
			sorted[j] = sorted[j - 1];
			j--;
		}
		sorted[j] = v;
	}
	return sorted[(n - 1) / 2];
}

beacon_state_t prox_zone(beacon_state_t prev, bool lock_pending, int8_t level,
			 uint8_t samples, int8_t green_th, int8_t blue_th)
{
	/* "Was green" includes a running lock grace: the PC isn't locked yet, so a
	 * level back inside the guard band should cancel the lock, not need the
	 * full threshold again. */
	bool was_green = (prev == STATE_GREEN) || lock_pending;
	/* int, so a threshold near the bottom of int8_t can't wrap. */
	int green = (int)green_th;
	int blue = (int)blue_th;

	/* Once in a closer zone, the level must fall a few dB below the threshold
	 * before the zone drops back. */
	if (was_green) {
		green -= PROX_HYSTERESIS;
	}
	if (was_green || prev == STATE_RED) {
		blue -= PROX_HYSTERESIS;
	}

	if (level >= green) {
		if (was_green || samples >= PROX_MIN_SAMPLES) {
			return STATE_GREEN;
		}
		return STATE_RED;   /* strong, but not confirmed yet: seen, not close */
	}
	if (level >= blue) {
		return STATE_RED;
	}
	return STATE_BLUE;
}
