package com.lingcanvas.ai.creation;

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import java.util.Map;
import java.io.IOException;
import java.security.MessageDigest;
import jakarta.annotation.PostConstruct;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class PrivateAssetStore {
    private final MinioClient client;
    private final String bucket;

    PrivateAssetStore(@Value("${ai.storage.endpoint}") String endpoint,
                      @Value("${ai.storage.access-key}") String accessKey,
                      @Value("${ai.storage.secret-key}") String secretKey,
                      @Value("${ai.storage.bucket}") String bucket) {
        this.client = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
        client.setTimeout(3000, 8000, 8000);
        this.bucket = bucket;
    }

    @PostConstruct
    void ensurePrivateBucket() throws Exception {
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
        }
    }

    void ensureUploaded(String key, byte[] bytes, byte[] digest) throws Exception {
        ensureUploaded(key,bytes,digest,"image/png");
    }

    void ensureThumbnail(String key, byte[] bytes, byte[] digest) throws Exception {
        ensureUploaded(key,bytes,digest,"image/jpeg");
    }

    private void ensureUploaded(String key, byte[] bytes, byte[] digest, String mediaType) throws Exception {
        ImagePayload.checkSize(bytes.length);
        // An earlier PUT may have succeeded even if its response or verification was lost.
        try {
            readVerified(key, digest);
            return;
        } catch (ErrorResponseException missing) {
            if (!"NoSuchKey".equals(missing.errorResponse().code())) throw missing;
        }
        client.putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                .extraHeaders(Map.of("If-None-Match", "*"))
                .stream(new ByteArrayInputStream(bytes), bytes.length, -1).contentType(mediaType).build());
        readVerified(key, digest);
    }

    byte[] readVerified(String key, byte[] digest) throws Exception {
        try (InputStream stream = client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            int limit = ImagePayload.MAX_BYTES;
            byte[] data = stream.readNBytes(limit + 1);
            if (data.length == 0 || data.length > limit
                    || !MessageDigest.isEqual(digest, MessageDigest.getInstance("SHA-256").digest(data))) {
                throw new IOException("Asset checksum mismatch");
            }
            return data;
        }
    }

    long length(String key) throws Exception {
        return client.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build()).size();
    }
}
