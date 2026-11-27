/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Host tests for src/totp.c: FIPS 180-4 SHA-1, RFC 2202 HMAC-SHA1,
 * RFC 4226 HOTP and RFC 6238 TOTP (SHA-1) vectors.
 */
#include <stdio.h>
#include <string.h>

#include "totp.h"

static int failures;

static void hex(const uint8_t *p, size_t n, char *out)
{
	for (size_t i = 0; i < n; i++) {
		sprintf(out + 2 * i, "%02x", p[i]);
	}
}

static void check_hex(const char *name, const uint8_t *got, size_t n, const char *want)
{
	char buf[2 * 64 + 1];

	hex(got, n, buf);
	if (strcmp(buf, want) != 0) {
		printf("FAIL %s: got %s want %s\n", name, buf, want);
		failures++;
	}
}

static void check_u32(const char *name, uint32_t got, uint32_t want)
{
	if (got != want) {
		printf("FAIL %s: got %u want %u\n", name, (unsigned)got, (unsigned)want);
		failures++;
	}
}

int main(void)
{
	uint8_t d[SHA1_DIGEST_LEN];

	/* FIPS 180-4 / NIST examples */
	sha1((const uint8_t *)"abc", 3, d);
	check_hex("sha1 abc", d, sizeof(d), "a9993e364706816aba3e25717850c26c9cd0d89d");
	sha1((const uint8_t *)"", 0, d);
	check_hex("sha1 empty", d, sizeof(d), "da39a3ee5e6b4b0d3255bfef95601890afd80709");
	{
		const char *m = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";

		sha1((const uint8_t *)m, strlen(m), d);
		check_hex("sha1 448", d, sizeof(d), "84983e441c3bd26ebaae4aa1f95129e5e54670f1");
	}

	/* RFC 2202 test cases 1, 2 and 6 (key longer than a block) */
	{
		uint8_t k[20];

		memset(k, 0x0b, sizeof(k));
		hmac_sha1(k, sizeof(k), (const uint8_t *)"Hi There", 8, d);
		check_hex("hmac 1", d, sizeof(d), "b617318655057264e28bc0b6fb378c8ef146be00");
	}
	hmac_sha1((const uint8_t *)"Jefe", 4,
		  (const uint8_t *)"what do ya want for nothing?", 28, d);
	check_hex("hmac 2", d, sizeof(d), "effcdf6ae5eb2fa2d27416d5f184df9c259a7c79");
	{
		uint8_t k[80];
		const char *m = "Test Using Larger Than Block-Size Key - Hash Key First";

		memset(k, 0xaa, sizeof(k));
		hmac_sha1(k, sizeof(k), (const uint8_t *)m, strlen(m), d);
		check_hex("hmac 6", d, sizeof(d), "aa4ae5e15272d00e95705637ce8a3b55ed402112");
	}

	const uint8_t *key = (const uint8_t *)"12345678901234567890";

	/* RFC 4226 Appendix D (6 digits) */
	static const uint32_t hotp_want[] = {
		755224, 287082, 359152, 969429, 338314,
		254676, 287922, 162583, 399871, 520489,
	};
	for (unsigned int i = 0; i < 10; i++) {
		char name[16];

		snprintf(name, sizeof(name), "hotp %u", i);
		check_u32(name, hotp(key, 20, i, 6), hotp_want[i]);
	}

	/* RFC 6238 Appendix B, SHA-1 (8 digits), plus the 6-digit form */
	check_u32("totp 59", totp(key, 20, 59ULL, 8), 94287082U);
	check_u32("totp 1111111109", totp(key, 20, 1111111109ULL, 8), 7081804U);
	check_u32("totp 1111111111", totp(key, 20, 1111111111ULL, 8), 14050471U);
	check_u32("totp 1234567890", totp(key, 20, 1234567890ULL, 8), 89005924U);
	check_u32("totp 2000000000", totp(key, 20, 2000000000ULL, 8), 69279037U);
	check_u32("totp 20000000000", totp(key, 20, 20000000000ULL, 8), 65353130U);
	check_u32("totp 59 6dig", totp(key, 20, 59ULL, 6), 287082U);

	if (failures) {
		printf("totp_test: %d FAILED\n", failures);
		return 1;
	}
	printf("totp_test: all passed\n");
	return 0;
}
