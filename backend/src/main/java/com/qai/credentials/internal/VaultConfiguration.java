package com.qai.credentials.internal;

import com.qai.credentials.VaultProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class VaultConfiguration {

    /** Fails startup if the master key is missing or not 32 bytes. */
    @Bean
    EnvelopeCipher envelopeCipher(VaultProperties properties) {
        return new EnvelopeCipher(
            properties.keyId(),
            properties.masterKey(),
            properties.previousKeys()
        );
    }
}
