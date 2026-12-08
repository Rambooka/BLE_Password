/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Host tests for src/proximity.c: the median-of-a-time-window RSSI filter and
 * the zone decision (hysteresis, sample-count rule, lock-grace recovery).
 */
#include <stdio.h>

#include "proximity.h"

static int failures;

static void check_int(const char *name, int got, int want)
{
	if (got != want) {
		printf("FAIL %s: got %d want %d\n", name, got, want);
		failures++;
	}
}

/* Feed `n` samples of `rssi`, `step_ms` apart, starting after *t. */
static int8_t feed(struct prox_filter *f, int64_t *t, int n, int step_ms, int8_t rssi)
{
	int8_t level = 0;

	for (int i = 0; i < n; i++) {
		*t += step_ms;
		level = prox_add(f, *t, rssi);
	}
	return level;
}

static void test_median(void)
{
	struct prox_filter f;
	int64_t t = 1000;

	prox_reset(&f);
	check_int("single sample", prox_add(&f, t, -70), -70);
	check_int("single count", prox_count(&f), 1);

	/* Even count: the weaker of the two middle values. */
	check_int("two samples", prox_add(&f, t + 10, -90), -90);

	/* Downward glitches (a body shadowing the phone): 5 of 20 samples drop
	 * 35 dB.  A mean would read -68.75; the median doesn't move. */
	prox_reset(&f);
	t = 1000;
	(void)feed(&f, &t, 10, 100, -60);
	(void)feed(&f, &t, 5, 100, -95);
	check_int("dips ignored", feed(&f, &t, 5, 100, -60), -60);

	/* Upward glitches (a lucky reflection) are ignored just the same. */
	prox_reset(&f);
	t = 1000;
	(void)feed(&f, &t, 10, 100, -85);
	check_int("spikes ignored", feed(&f, &t, 3, 100, -40), -85);

	/* Every third packet bad, spread through the window: still the good
	 * level, never an in-between value. */
	prox_reset(&f);
	t = 1000;
	for (int i = 0; i < 6; i++) {
		(void)feed(&f, &t, 1, 100, -60);
		(void)feed(&f, &t, 1, 100, -60);
		(void)feed(&f, &t, 1, 100, -95);
	}
	check_int("1 in 3 bad", prox_add(&f, t + 100, -60), -60);
}

static void test_window(void)
{
	struct prox_filter f;
	int64_t t = 1000;

	/* A real move away: the level follows once more than half the window
	 * agrees, i.e. after about PROX_WINDOW_MS / 2. */
	prox_reset(&f);
	(void)feed(&f, &t, 30, 100, -60);
	check_int("1.0 s weak: still strong", feed(&f, &t, 10, 100, -95), -60);
	check_int("2.0 s weak: now weak", feed(&f, &t, 10, 100, -95), -95);

	/* Old samples age out: after a silence only the new sample counts. */
	prox_reset(&f);
	t = 1000;
	(void)feed(&f, &t, 20, 100, -50);
	t += PROX_WINDOW_MS + 1;
	check_int("after silence: level", prox_add(&f, t, -88), -88);
	check_int("after silence: count", prox_count(&f), 1);

	/* Exactly at the window edge a sample still counts. */
	prox_reset(&f);
	(void)prox_add(&f, 5000, -50);
	(void)prox_add(&f, 5000 + PROX_WINDOW_MS, -50);
	check_int("edge kept", prox_count(&f), 2);
	(void)prox_add(&f, 5001 + PROX_WINDOW_MS, -50);
	check_int("past edge dropped", prox_count(&f), 2);

	/* More samples than the ring holds: the newest PROX_MAX_SAMPLES win. */
	prox_reset(&f);
	t = 1000;
	(void)feed(&f, &t, 20, 10, -40);
	check_int("ring full: level", feed(&f, &t, PROX_MAX_SAMPLES, 10, -77), -77);
	check_int("ring full: count", prox_count(&f), PROX_MAX_SAMPLES);
}

static void test_zone(void)
{
	const int8_t g = -70;
	const int8_t b = -100;

	/* Entering green needs PROX_MIN_SAMPLES; until then "seen, not close". */
	check_int("enter: 1 sample", prox_zone(STATE_BLUE, false, -50, 1, g, b), STATE_RED);
	check_int("enter: 2 samples", prox_zone(STATE_RED, false, -50, 2, g, b), STATE_RED);
	check_int("enter: 3 samples", prox_zone(STATE_RED, false, -50, 3, g, b), STATE_GREEN);
	check_int("enter: at threshold", prox_zone(STATE_RED, false, -70, 9, g, b), STATE_GREEN);
	check_int("enter: just under", prox_zone(STATE_RED, false, -71, 9, g, b), STATE_RED);

	/* Green hysteresis: stays green down to threshold - PROX_HYSTERESIS, and
	 * needs no sample count to stay (or to leave). */
	check_int("stay: in guard band", prox_zone(STATE_GREEN, false, -74, 1, g, b), STATE_GREEN);
	check_int("leave: below band", prox_zone(STATE_GREEN, false, -75, 1, g, b), STATE_RED);
	check_int("leave: straight to blue", prox_zone(STATE_GREEN, false, -105, 1, g, b),
		  STATE_BLUE);

	/* During the lock grace the zone still counts as green: a level back in
	 * the guard band recovers at once, even on a single sample. */
	check_int("grace: recover", prox_zone(STATE_RED, true, -73, 1, g, b), STATE_GREEN);
	check_int("grace: still low", prox_zone(STATE_RED, true, -80, 9, g, b), STATE_RED);
	check_int("no grace: no recover", prox_zone(STATE_RED, false, -73, 9, g, b), STATE_RED);

	/* Blue hysteresis. */
	check_int("red: in blue band", prox_zone(STATE_RED, false, -103, 5, g, b), STATE_RED);
	check_int("red: below band", prox_zone(STATE_RED, false, -105, 5, g, b), STATE_BLUE);
	check_int("blue: needs threshold", prox_zone(STATE_BLUE, false, -101, 5, g, b), STATE_BLUE);
	check_int("blue: at threshold", prox_zone(STATE_BLUE, false, -100, 5, g, b), STATE_RED);

	/* Thresholds at the bottom of the range must not overflow int8_t. */
	check_int("min thresholds", prox_zone(STATE_GREEN, false, -128, 5, -119, -120),
		  STATE_BLUE);

	/* The 2026-12 field report: green=-96 blue=-100, level -82.  Nothing the
	 * radio can receive (about -95 dBm) leaves green by level, so that lock
	 * came from the no-beacon timeout, not from the filter. */
	check_int("report: -82", prox_zone(STATE_GREEN, false, -82, 20, -96, -100), STATE_GREEN);
	check_int("report: -100", prox_zone(STATE_GREEN, false, -100, 1, -96, -100), STATE_GREEN);
}

int main(void)
{
	test_median();
	test_window();
	test_zone();

	if (failures) {
		printf("proximity_test: %d FAILED\n", failures);
		return 1;
	}
	printf("proximity_test: all passed\n");
	return 0;
}
