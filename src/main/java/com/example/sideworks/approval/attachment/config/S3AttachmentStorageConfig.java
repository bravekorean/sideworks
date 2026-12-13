package com.example.sideworks.approval.attachment.config;

import com.example.sideworks.approval.attachment.storage.FileStorage;
import com.example.sideworks.approval.attachment.storage.S3FileStorage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.Duration;

/** {@code app.attachment.storage-type=s3}일 때만 S3 저장소를 만든다. 기본값(local)은 {@code LocalFileStorage}가 맡는다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.attachment.storage-type", havingValue = "s3")
public class S3AttachmentStorageConfig {

    /** 호출 하나(재시도 포함)의 상한. 업로드 한도(20MB) 전송을 기다리되 요청 스레드를 무한히 잡지 않는다. */
    static final Duration API_CALL_TIMEOUT = Duration.ofMinutes(2);

    @Bean(destroyMethod = "close")
    S3Client attachmentS3Client(@Value("${app.attachment.s3.region}") String region) {
        return S3Client.builder()
                .region(Region.of(region))
                .overrideConfiguration(c -> c.apiCallTimeout(API_CALL_TIMEOUT))
                .build();
    }

    @Bean
    FileStorage s3FileStorage(S3Client attachmentS3Client, @Value("${app.attachment.s3.bucket}") String bucket) {
        return new S3FileStorage(attachmentS3Client, bucket);
    }
}
