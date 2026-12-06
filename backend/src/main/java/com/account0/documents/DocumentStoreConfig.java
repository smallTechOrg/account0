package com.account0.documents;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.time.Clock;

/**
 * Picks the document store: {@link GcsStore} when a bucket is configured ({@code ACCOUNT0_DOCUMENTS_BUCKET} or
 * {@code account0.documents.bucket}), otherwise {@link LocalFolderStore} under {@code account0.data-dir}.
 */
@Configuration
public class DocumentStoreConfig {
    private static final Logger log = LoggerFactory.getLogger(DocumentStoreConfig.class);
    public static final String DEFAULT_GCS_BASE_URL = "https://storage.googleapis.com";
    public static final String DEFAULT_TOKEN_URL = "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token";

    @Bean
    public DocumentStore documentStore(
            @Value("${account0.documents.bucket:${ACCOUNT0_DOCUMENTS_BUCKET:}}") String bucket,
            @Value("${account0.data-dir}") String dataDir,
            @Value("${account0.documents.gcs-base-url:" + DEFAULT_GCS_BASE_URL + "}") String baseUrl,
            @Value("${account0.documents.gcs-token-url:" + DEFAULT_TOKEN_URL + "}") String tokenUrl) {
        if (bucket == null || bucket.isBlank()) {
            LocalFolderStore s = new LocalFolderStore(Path.of(dataDir));
            log.info("document store: local folder {}", s.dir());
            return s;
        }
        log.info("document store: GCS bucket {} via {}", bucket.trim(), baseUrl);
        return new GcsStore(bucket.trim(), baseUrl, tokenUrl, Clock.systemUTC());
    }
}
