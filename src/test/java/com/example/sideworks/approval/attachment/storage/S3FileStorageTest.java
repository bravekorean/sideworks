package com.example.sideworks.approval.attachment.storage;

import com.example.sideworks.common.exception.BusinessException;
import com.example.sideworks.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ResourceRegionHttpMessageConverter;
import org.springframework.mock.http.MockHttpOutputMessage;
import org.springframework.mock.web.MockMultipartFile;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class S3FileStorageTest {

    private static final String BUCKET = "sideworks-attachments";

    private final S3Client client = mock(S3Client.class);
    private final S3FileStorage storage = new S3FileStorage(client, BUCKET);

    @Test
    void 문서_첨부는_접두사_아래_UUID_키로_암호화해_덮어쓰기_없이_저장한다() {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());
        MockMultipartFile file = new MockMultipartFile("files", "견적서.pdf", "application/pdf", "%PDF-test".getBytes());

        FileStorage.StoredFile stored = storage.store(7L, file);

        ArgumentCaptor<PutObjectRequest> request = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(client).putObject(request.capture(), any(RequestBody.class));
        assertThat(stored.storageKey()).matches("7/[0-9a-f-]{36}");
        assertThat(request.getValue().bucket()).isEqualTo(BUCKET);
        assertThat(request.getValue().key()).isEqualTo("approval-attachments/" + stored.storageKey());
        assertThat(request.getValue().contentLength()).isEqualTo(file.getSize());
        assertThat(request.getValue().serverSideEncryption()).isEqualTo(ServerSideEncryption.AES256);
        assertThat(request.getValue().ifNoneMatch()).isEqualTo("*");
    }

    @Test
    void 문서_전_첨부는_unbound_키로_저장한다() {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenReturn(PutObjectResponse.builder().build());

        FileStorage.StoredFile stored = storage.storeUnbound(new MockMultipartFile("files", "a.png", "image/png", new byte[]{1}));

        assertThat(stored.storageKey()).matches("unbound/[0-9a-f-]{36}");
    }

    @Test
    void 업로드가_실패하면_남았을_수_있는_객체를_지우고_저장_실패로_응답한다() {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(SdkClientException.create("timeout"));

        assertThatThrownBy(() -> storage.store(1L, new MockMultipartFile("files", "a.pdf", "application/pdf", new byte[]{1})))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ATTACHMENT_STORAGE_FAILED));
        verify(client).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void 같은_키가_이미_있어_412로_실패하면_기존_객체를_지우지_않는다() {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().statusCode(412).build());

        assertThatThrownBy(() -> storage.store(1L, new MockMultipartFile("files", "a.pdf", "application/pdf", new byte[]{1})))
                .isInstanceOf(BusinessException.class);
        verify(client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void 정리_삭제가_실패해도_원래_저장_실패로_응답한다() {
        when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().statusCode(500).build());
        when(client.deleteObject(any(DeleteObjectRequest.class)))
                .thenThrow(SdkClientException.create("no credentials"));

        assertThatThrownBy(() -> storage.store(1L, new MockMultipartFile("files", "a.pdf", "application/pdf", new byte[]{1})))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ATTACHMENT_STORAGE_FAILED));
        verify(client).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void 원본을_읽지_못하면_S3를_호출하지_않는다() throws Exception {
        MultipartFile file = mock(MultipartFile.class);
        when(file.getSize()).thenReturn(1L);
        when(file.getInputStream()).thenThrow(new IOException("closed"));

        assertThatThrownBy(() -> storage.store(1L, file)).isInstanceOf(BusinessException.class);
        verify(client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        verify(client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void 저장된_객체를_여러_번_읽을_수_있다() throws Exception {
        String key = "3/123e4567-e89b-12d3-a456-426614174000";
        byte[] bytes = "%PDF-test".getBytes();
        when(client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength((long) bytes.length).build());
        when(client.getObject(any(GetObjectRequest.class)))
                .thenAnswer(invocation -> new ResponseInputStream<>(GetObjectResponse.builder().build(),
                        AbortableInputStream.create(new ByteArrayInputStream(bytes))));

        Resource resource = storage.load(key);

        assertThat(resource.contentLength()).isEqualTo(bytes.length);
        assertThat(resource.getContentAsByteArray()).isEqualTo(bytes);
        assertThat(resource.getContentAsByteArray()).isEqualTo(bytes);
        ArgumentCaptor<HeadObjectRequest> head = ArgumentCaptor.forClass(HeadObjectRequest.class);
        verify(client).headObject(head.capture());
        assertThat(head.getValue().key()).isEqualTo("approval-attachments/" + key);
    }

    @ParameterizedTest
    @CsvSource({"'bytes=2-4', 'DF-'", "'bytes=-4', 'test'", "'bytes=0-0', '%'"})
    void Range_요청은_요청한_구간의_바이트만_응답한다(String range, String expected) throws Exception {
        String key = "3/123e4567-e89b-12d3-a456-426614174000";
        byte[] bytes = "%PDF-test".getBytes();
        when(client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentLength((long) bytes.length).build());
        when(client.getObject(any(GetObjectRequest.class)))
                .thenAnswer(invocation -> new ResponseInputStream<>(GetObjectResponse.builder().build(),
                        AbortableInputStream.create(new ByteArrayInputStream(bytes))));
        Resource resource = storage.load(key);
        ResourceRegion region = HttpRange.parseRanges(range).get(0).toResourceRegion(resource);
        MockHttpOutputMessage output = new MockHttpOutputMessage();

        new ResourceRegionHttpMessageConverter().write(region, MediaType.APPLICATION_OCTET_STREAM, output);

        assertThat(output.getBodyAsString()).isEqualTo(expected);
        assertThat(output.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).endsWith("/" + bytes.length);
    }

    @Test
    void 로그용_예외_요약에는_메시지가_들어가지_않는다() {
        Throwable error = SdkClientException.builder()
                .message("bucket sideworks-attachments key approval-attachments/1/abc")
                .cause(new IOException("approval-attachments/1/abc"))
                .build();

        assertThat(S3FileStorage.describe(error))
                .isEqualTo("SdkClientException <- IOException")
                .doesNotContain("approval-attachments");
    }

    @Test
    void 없는_객체는_첨부_없음으로_응답한다() {
        when(client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(404).build());

        assertThatThrownBy(() -> storage.load("3/123e4567-e89b-12d3-a456-426614174000"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ATTACHMENT_NOT_FOUND));
    }

    @Test
    void 서버가_만든_형식이_아닌_키는_S3를_호출하지_않고_거절한다() {
        assertThatThrownBy(() -> storage.load("../other/123e4567-e89b-12d3-a456-426614174000"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> storage.load("3/../../secret"))
                .isInstanceOf(BusinessException.class);
        verify(client, never()).headObject(any(HeadObjectRequest.class));
    }

    @Test
    void 버킷_이름이_없으면_기동하지_않는다() {
        assertThatThrownBy(() -> new S3FileStorage(client, " "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
