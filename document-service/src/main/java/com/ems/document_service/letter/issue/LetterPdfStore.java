package com.ems.document_service.letter.issue;

import com.ems.common.storage.StorageService;
import com.ems.document_service.document.DocumentService;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Letter PDFs in the private {@value DocumentService#BUCKET} bucket, through the clients that
 * ems-common's storage auto-configuration provides. Writes are create-only ({@code If-None-Match:
 * *}): a stored PDF is never replaced, so a retried attempt finds the first one instead.
 */
@Component
public class LetterPdfStore {
    static final long MAX_BYTES = 20L * 1024 * 1024;

    public static class StorageUnavailable extends RuntimeException {
        StorageUnavailable(String message) {
            super(message);
        }
    }

    private final ObjectProvider<S3Client> client;
    private final ObjectProvider<StorageService> storage;

    public LetterPdfStore(ObjectProvider<S3Client> client, ObjectProvider<StorageService> storage) {
        this.client = client;
        this.storage = storage;
    }

    /** Writes the PDF unless the key already exists. Returns false if it existed. */
    public boolean putIfAbsent(String key, byte[] pdf) {
        try {
            s3().putObject(
                            PutObjectRequest.builder()
                                    .bucket(DocumentService.BUCKET)
                                    .key(key)
                                    .contentType("application/pdf")
                                    .contentLength((long) pdf.length)
                                    .overrideConfiguration(c -> c.putHeader("If-None-Match", "*"))
                                    .build(),
                            RequestBody.fromBytes(pdf));
            return true;
        } catch (S3Exception e) {
            // 412: already written by an earlier attempt; 409: a concurrent conditional write.
            if (e.statusCode() == 412 || e.statusCode() == 409) return false;
            throw new StorageUnavailable("Storage refused the PDF (" + e.statusCode() + ")");
        } catch (software.amazon.awssdk.core.exception.SdkClientException e) {
            throw new StorageUnavailable("Storage is unreachable");
        }
    }

    public byte[] read(String key) {
        try {
            var head = s3().headObject(r -> r.bucket(DocumentService.BUCKET).key(key));
            if (head.contentLength() == null || head.contentLength() > MAX_BYTES)
                throw new IllegalStateException("The stored PDF is too large");
            return s3().getObjectAsBytes(r -> r.bucket(DocumentService.BUCKET).key(key))
                    .asByteArray();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) throw new IllegalStateException("The stored PDF is missing");
            throw new StorageUnavailable("Storage refused the read (" + e.statusCode() + ")");
        } catch (software.amazon.awssdk.core.exception.SdkClientException e) {
            throw new StorageUnavailable("Storage is unreachable");
        }
    }

    public String signedUrl(String key, Duration ttl) {
        StorageService s = storage.getIfAvailable();
        if (s == null) throw new StorageUnavailable("Document storage is not configured");
        return s.presignedDownload(DocumentService.BUCKET, key, ttl);
    }

    private S3Client s3() {
        S3Client c = client.getIfAvailable();
        if (c == null) throw new StorageUnavailable("Document storage is not configured");
        return c;
    }
}
