package com.qai.artifacts.storage.local;

import com.qai.artifacts.storage.StorageProperties;
import com.qai.artifacts.storage.StorageService;
import java.nio.file.Path;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Selects the storage backend from {@code qai.storage.backend}. */
@Configuration(proxyBeanMethods = false)
public class StorageConfiguration {

    @Bean
    @ConditionalOnProperty(
        prefix = "qai.storage",
        name = "backend",
        havingValue = "local",
        matchIfMissing = true
    )
    StorageService localStorageService(StorageProperties properties) {
        return new LocalFileSystemStorageService(
            Path.of(properties.root()),
            optional(properties.repositoriesRoot()),
            optional(properties.temporaryRoot())
        );
    }

    private static Path optional(String path) {
        return path == null || path.isBlank() ? null : Path.of(path);
    }
}
