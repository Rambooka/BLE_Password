/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * SHA-1 (FIPS 180-4), HMAC-SHA1 (RFC 2104), HOTP (RFC 4226), TOTP (RFC 6238).
 * SHA-1 is only used inside HMAC here, where its collision weakness doesn't
 * matter — it's what the TOTP standard and every authenticator app use.
 */
#include "totp.h"

#include <string.h>

#define SHA1_BLOCK_LEN 64

static uint32_t rol32(uint32_t x, unsigned int n)
{
	return (x << n) | (x >> (32U - n));
}

struct sha1_ctx {
	uint32_t h[5];
	uint8_t  buf[SHA1_BLOCK_LEN];
	size_t   buf_len;
	uint64_t total;
};

static void sha1_block(struct sha1_ctx *c, const uint8_t *p)
{
	uint32_t w[80];

	for (int i = 0; i < 16; i++) {
		w[i] = ((uint32_t)p[4 * i] << 24) | ((uint32_t)p[4 * i + 1] << 16) |
		       ((uint32_t)p[4 * i + 2] << 8) | (uint32_t)p[4 * i + 3];
	}
	for (int i = 16; i < 80; i++) {
		w[i] = rol32(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
	}

	uint32_t a = c->h[0], b = c->h[1], cc = c->h[2], d = c->h[3], e = c->h[4];

	for (int i = 0; i < 80; i++) {
		uint32_t f, k;

		if (i < 20) {
			f = (b & cc) | (~b & d);
			k = 0x5A827999U;
		} else if (i < 40) {
			f = b ^ cc ^ d;
			k = 0x6ED9EBA1U;
		} else if (i < 60) {
			f = (b & cc) | (b & d) | (cc & d);
			k = 0x8F1BBCDCU;
		} else {
			f = b ^ cc ^ d;
			k = 0xCA62C1D6U;
		}
		uint32_t t = rol32(a, 5) + f + e + k + w[i];

		e = d;
		d = cc;
		cc = rol32(b, 30);
		b = a;
		a = t;
	}
	c->h[0] += a;
	c->h[1] += b;
	c->h[2] += cc;
	c->h[3] += d;
	c->h[4] += e;
}

static void sha1_init(struct sha1_ctx *c)
{
	c->h[0] = 0x67452301U;
	c->h[1] = 0xEFCDAB89U;
	c->h[2] = 0x98BADCFEU;
	c->h[3] = 0x10325476U;
	c->h[4] = 0xC3D2E1F0U;
	c->buf_len = 0;
	c->total = 0;
}

static void sha1_update(struct sha1_ctx *c, const uint8_t *p, size_t len)
{
	c->total += len;
	while (len > 0) {
		size_t n = SHA1_BLOCK_LEN - c->buf_len;

		if (n > len) {
			n = len;
		}
		memcpy(c->buf + c->buf_len, p, n);
		c->buf_len += n;
		p += n;
		len -= n;
		if (c->buf_len == SHA1_BLOCK_LEN) {
			sha1_block(c, c->buf);
			c->buf_len = 0;
		}
	}
}

static void sha1_final(struct sha1_ctx *c, uint8_t out[SHA1_DIGEST_LEN])
{
	uint64_t bits = c->total * 8U;
	static const uint8_t pad80 = 0x80;
	static const uint8_t zero;

	sha1_update(c, &pad80, 1);
	while (c->buf_len != SHA1_BLOCK_LEN - 8) {
		sha1_update(c, &zero, 1);
	}
	uint8_t len_be[8];

	for (int i = 0; i < 8; i++) {
		len_be[i] = (uint8_t)(bits >> (56 - 8 * i));
	}
	sha1_update(c, len_be, sizeof(len_be));
	for (int i = 0; i < 5; i++) {
		out[4 * i]     = (uint8_t)(c->h[i] >> 24);
		out[4 * i + 1] = (uint8_t)(c->h[i] >> 16);
		out[4 * i + 2] = (uint8_t)(c->h[i] >> 8);
		out[4 * i + 3] = (uint8_t)c->h[i];
	}
	memset(c, 0, sizeof(*c));
}

void sha1(const uint8_t *msg, size_t len, uint8_t out[SHA1_DIGEST_LEN])
{
	struct sha1_ctx c;

	sha1_init(&c);
	sha1_update(&c, msg, len);
	sha1_final(&c, out);
}

void hmac_sha1(const uint8_t *key, size_t key_len,
	       const uint8_t *msg, size_t msg_len,
	       uint8_t out[SHA1_DIGEST_LEN])
{
	uint8_t k[SHA1_BLOCK_LEN] = {0};
	uint8_t pad[SHA1_BLOCK_LEN];
	uint8_t inner[SHA1_DIGEST_LEN];
	struct sha1_ctx c;

	if (key_len > SHA1_BLOCK_LEN) {
		sha1(key, key_len, k);
	} else {
		memcpy(k, key, key_len);
	}

	for (int i = 0; i < SHA1_BLOCK_LEN; i++) {
		pad[i] = k[i] ^ 0x36U;
	}
	sha1_init(&c);
	sha1_update(&c, pad, sizeof(pad));
	sha1_update(&c, msg, msg_len);
	sha1_final(&c, inner);

	for (int i = 0; i < SHA1_BLOCK_LEN; i++) {
		pad[i] = k[i] ^ 0x5CU;
	}
	sha1_init(&c);
	sha1_update(&c, pad, sizeof(pad));
	sha1_update(&c, inner, sizeof(inner));
	sha1_final(&c, out);

	memset(k, 0, sizeof(k));
	memset(pad, 0, sizeof(pad));
	memset(inner, 0, sizeof(inner));
}

uint32_t hotp(const uint8_t *key, size_t key_len, uint64_t counter, int digits)
{
	uint8_t msg[8];
	uint8_t mac[SHA1_DIGEST_LEN];

	for (int i = 0; i < 8; i++) {
		msg[i] = (uint8_t)(counter >> (56 - 8 * i));
	}
	hmac_sha1(key, key_len, msg, sizeof(msg), mac);

	unsigned int off = mac[SHA1_DIGEST_LEN - 1] & 0x0FU;
	uint32_t bin = ((uint32_t)(mac[off] & 0x7FU) << 24) |
		       ((uint32_t)mac[off + 1] << 16) |
		       ((uint32_t)mac[off + 2] << 8) |
		       (uint32_t)mac[off + 3];
	uint32_t mod = 1;

	if (digits < 1) {
		digits = 1;
	} else if (digits > 9) {
		digits = 9;
	}
	for (int i = 0; i < digits; i++) {
		mod *= 10U;
	}
	memset(mac, 0, sizeof(mac));
	return bin % mod;
}

uint32_t totp(const uint8_t *key, size_t key_len, uint64_t unix_s, int digits)
{
	return hotp(key, key_len, unix_s / TOTP_STEP_S, digits);
}
