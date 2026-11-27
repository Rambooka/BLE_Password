/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * TOTP (RFC 6238) for the "2 taps → type the 2FA code" gesture (fw 1.6.0+).
 *
 * HMAC-SHA1, 30-second steps, 6 digits: what Google/Microsoft Authenticator
 * and nearly every site's "scan this QR code" setup use.  The secret is the
 * raw key bytes (the app decodes the base32 text the site shows).  Plain C
 * with no Zephyr dependencies so it is unit-tested on the host (tests/host/).
 */
#ifndef TOTP_H_
#define TOTP_H_

#include <stddef.h>
#include <stdint.h>

#define SHA1_DIGEST_LEN   20
#define TOTP_KEY_MAX_LEN  64
#define TOTP_STEP_S       30
#define TOTP_DIGITS       6

void sha1(const uint8_t *msg, size_t len, uint8_t out[SHA1_DIGEST_LEN]);

/* HMAC-SHA1 (RFC 2104).  Keys longer than 64 bytes are hashed first. */
void hmac_sha1(const uint8_t *key, size_t key_len,
	       const uint8_t *msg, size_t msg_len,
	       uint8_t out[SHA1_DIGEST_LEN]);

/* HOTP (RFC 4226) value for an 8-byte counter, reduced to `digits` (1..9). */
uint32_t hotp(const uint8_t *key, size_t key_len, uint64_t counter, int digits);

/* TOTP (RFC 6238) for Unix time `unix_s`, TOTP_STEP_S steps. */
uint32_t totp(const uint8_t *key, size_t key_len, uint64_t unix_s, int digits);

#endif /* TOTP_H_ */
