package com.example.sideworks.approval.attachment.storage;

import com.example.sideworks.common.exception.BusinessException;
import com.example.sideworks.common.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 운영 첨부 저장소. 비공개 버킷에 SSE-S3로 저장하고, 자격 증명은 SDK 기본 공급자(EC2 IAM 역할)에서 얻는다.
 * DB의 storage_key는 로컬 저장소와 같은 형식(`{approvalId}/{UUID}`, `unbound/{UUID}`)이고, 객체 키는 그 앞에 고정 접두사를 붙인다.
 * IAM 정책을 이 접두사로 좁히기 위해서다.
 */
@Slf4j
public class S3FileStorage implements FileStorage {

    static final String KEY_PREFIX = "approval-attachments/";
    private static final String UNBOUND_PREFIX = "unbound/";
    private static final Pattern STORAGE_KEY = Pattern.compile("^(unbound|[1-9][0-9]*)/[0-9a-f-]{36}$");

    private final S3Client client;
    private final String bucket;

    public S3FileStorage(S3Client client, String bucket) {
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("app.attachment.s3.bucket is required when storage-type=s3");
        }
        this.client = client;
        this.bucket = bucket;
    }

    @Override
    public StoredFile store(Long approvalId, MultipartFile file) {
        return write(approvalId + "/" + UUID.randomUUID(), file);
    }

    @Override
    public StoredFile storeUnbound(MultipartFile file) {
        return write(UNBOUND_PREFIX + UUID.randomUUID(), file);
    }

    private StoredFile write(String storageKey, MultipartFile file) {
        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucket)
                .key(objectKey(storageKey))
                // 원본 형식은 DB 메타데이터로 응답한다. 객체는 내려받기 전용으로 둔다.
                .contentType("application/octet-stream")
                .contentLength(file.getSize())
                .serverSideEncryption(ServerSideEncryption.AES256)
                // UUID 키라 충돌하지 않지만, 같은 키가 있으면 덮어쓰지 않고 412로 실패하게 한다.
                .ifNoneMatch("*")
                .build();
        InputStream input;
        try {
            input = file.getInputStream();
        } catch (IOException e) {
            // S3를 호출하기 전이라 정리할 객체가 없다.
            log.warn("Attachment upload source could not be read. exception={}", describe(e));
            throw new BusinessException(ErrorCode.ATTACHMENT_STORAGE_FAILED);
        }
        try (input) {
            client.putObject(request, RequestBody.fromInputStream(input, file.getSize()));
            return new StoredFile(storageKey);
        } catch (S3Exception e) {
            log.warn("Attachment S3 upload failed. status={} code={}", e.statusCode(), e.awsErrorDetails() == null ? null : e.awsErrorDetails().errorCode());
            // 412는 이 키에 다른 쓰기로 만든 객체가 이미 있다는 뜻이다. 이번 호출이 만든 객체가 아니므로 지우지 않는다.
            if (e.statusCode() != 412) {
                discardPossiblyStored(storageKey);
            }
            throw new BusinessException(ErrorCode.ATTACHMENT_STORAGE_FAILED);
        } catch (IOException | SdkException e) {
            // 자격 증명 없음(인스턴스 메타데이터 홉 제한 등)·연결 실패·시간 초과가 여기로 온다.
            // 예외 메시지에는 버킷·객체 키가 들어갈 수 있어 남기지 않고, 원인 사슬의 클래스 이름만 남긴다.
            log.warn("Attachment S3 upload failed. exception={}", describe(e));
            discardPossiblyStored(storageKey);
            throw new BusinessException(ErrorCode.ATTACHMENT_STORAGE_FAILED);
        }
    }

    /**
     * 실패한 업로드의 키에 객체가 남았을 수 있으면 지운다. SDK 재시도의 마지막 응답이 오류여도 앞선 시도가 저장됐을 수 있다.
     * 지워도 안전한 이유: 키는 이 호출에서 만든 새 UUID이고, 호출자는 저장이 성공해야 DB 행을 만든다. 그래서 이 키를 참조하는 행이 없고
     * 이 키에 쓰는 다른 호출도 없다. 삭제 실패(자격 증명 없음 등)는 경고만 남기고, 원래 실패를 그대로 응답한다.
     * 남는 위험: 시간 초과로 끊긴 PUT을 S3가 이 삭제보다 늦게 완료하면 고아 객체가 남는다. DB 참조가 없어 내려받을 경로가 없고 비용만 든다.
     */
    private void discardPossiblyStored(String storageKey) {
        delete(storageKey);
    }

    @Override
    public Resource load(String storageKey) {
        String key = objectKey(storageKey);
        try {
            HeadObjectResponse head = client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            return new S3ObjectResource(client, bucket, key, head.contentLength());
        } catch (NoSuchKeyException e) {
            throw new BusinessException(ErrorCode.ATTACHMENT_NOT_FOUND);
        } catch (S3Exception e) {
            // HEAD 응답은 본문이 없어 없는 키가 NoSuchKey가 아니라 상태 코드 404로만 온다.
            if (e.statusCode() == 404) {
                throw new BusinessException(ErrorCode.ATTACHMENT_NOT_FOUND);
            }
            log.warn("Attachment S3 head failed. status={}", e.statusCode());
            throw new BusinessException(ErrorCode.ATTACHMENT_STORAGE_FAILED);
        } catch (SdkException e) {
            log.warn("Attachment S3 head failed. exception={}", describe(e));
            throw new BusinessException(ErrorCode.ATTACHMENT_STORAGE_FAILED);
        }
    }

    @Override
    public void delete(String storageKey) {
        try {
            // S3 DeleteObject는 없는 키에도 성공으로 답한다.
            client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(objectKey(storageKey)).build());
        } catch (SdkException e) {
            log.warn("Attachment S3 object deletion failed. storageKeyHash={} exception={}", storageKey.hashCode(), describe(e));
        }
    }

    /** 로그용 예외 요약. 메시지(버킷·객체 키가 들어갈 수 있음) 없이 원인 사슬의 클래스 이름만 이어 붙인다. */
    static String describe(Throwable error) {
        StringBuilder chain = new StringBuilder();
        for (Throwable current = error; current != null && chain.length() < 300; current = current.getCause()) {
            if (!chain.isEmpty()) {
                chain.append(" <- ");
            }
            chain.append(current.getClass().getSimpleName());
            if (current.getCause() == current) {
                break;
            }
        }
        return chain.toString();
    }

    private static String objectKey(String storageKey) {
        if (storageKey == null || !STORAGE_KEY.matcher(storageKey).matches()) {
            throw new BusinessException(ErrorCode.ATTACHMENT_NOT_FOUND);
        }
        return KEY_PREFIX + storageKey;
    }

    /** 읽을 때마다 GetObject를 새로 연다. Range 요청처럼 여러 번 읽어도 동작한다. */
    static final class S3ObjectResource extends AbstractResource {

        private final S3Client client;
        private final String bucket;
        private final String key;
        private final long contentLength;

        S3ObjectResource(S3Client client, String bucket, String key, long contentLength) {
            this.client = client;
            this.bucket = bucket;
            this.key = key;
            this.contentLength = contentLength;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            try {
                return client.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build());
            } catch (SdkException e) {
                throw new IOException("S3 get failed", e);
            }
        }

        @Override
        public boolean exists() {
            return true;
        }

        @Override
        public long contentLength() {
            return contentLength;
        }

        @Override
        public String getDescription() {
            // 키를 로그·오류 메시지에 남기지 않는다.
            return "S3 attachment object";
        }
    }
}
