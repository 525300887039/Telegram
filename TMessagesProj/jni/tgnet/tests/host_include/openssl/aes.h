#ifndef TGNET_TEST_HOST_OPENSSL_AES_H
#define TGNET_TEST_HOST_OPENSSL_AES_H

#include_next <openssl/aes.h>

#if defined(__cplusplus)
extern "C" {
#endif

void AES_ctr128_encrypt(const unsigned char *in, unsigned char *out,
                        size_t length, const AES_KEY *key,
                        unsigned char ivec[AES_BLOCK_SIZE],
                        unsigned char ecount_buf[AES_BLOCK_SIZE],
                        unsigned int *num);

#if defined(__cplusplus)
}
#endif

#endif
