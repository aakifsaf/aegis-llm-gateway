package com.aegis.gateway.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyEncryptionServiceTest {

    @Test
    void encryptsAndDecryptsApiKeyRoundTrip() {
        ApiKeyEncryptionService service = new ApiKeyEncryptionService("super-secret-master-key");
        String plaintext = "sk-live-1234567890abcdef";

        String encrypted = service.encrypt(plaintext);
        assertThat(encrypted).startsWith("enc:v1:");
        assertThat(encrypted).doesNotContain(plaintext);

        assertThat(service.decrypt(encrypted)).isEqualTo(plaintext);
    }

    @Test
    void decryptHandlesPlaintextAndNullGracefully() {
        ApiKeyEncryptionService service = new ApiKeyEncryptionService("super-secret-master-key");

        assertThat(service.decrypt(null)).isNull();
        assertThat(service.decrypt("")).isEmpty();
        assertThat(service.decrypt("legacy-plain-key")).isEqualTo("legacy-plain-key");
    }
}
