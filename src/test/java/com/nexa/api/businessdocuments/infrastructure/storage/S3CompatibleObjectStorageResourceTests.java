package com.nexa.api.businessdocuments.infrastructure.storage;

import com.nexa.api.shared.application.error.TechnicalFailureException;
import com.nexa.api.shared.application.port.out.TechnicalMetricsPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class S3CompatibleObjectStorageResourceTests {
    private static final long MAXIMUM_BYTES = 52_428_800;
    @TempDir Path temporaryDirectory;
    private final HttpClient client = mock(HttpClient.class);
    private final TechnicalMetricsPort metrics = mock(TechnicalMetricsPort.class);
    private final TechnicalMetricsPort.TimerSample timer = mock(TechnicalMetricsPort.TimerSample.class);
    private final AtomicInteger requests = new AtomicInteger();

    @ParameterizedTest
    @ValueSource(longs = {0, 1, 8192, MAXIMUM_BYTES})
    void oversizedInputStopsAfterDeclaredLengthPlusOneAndRemovesStagingFile(long declared) throws Exception {
        GeneratedInput input = new GeneratedInput(declared + 10_000);
        var storage = storage();

        assertThatThrownBy(() -> storage.put("documents/test.pdf", input, declared, "application/pdf"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("declared length");

        assertThat(input.consumed).isEqualTo(declared + 1);
        assertThat(input.closed).isFalse();
        verifyNoInteractions(client);
        assertNoTemporaryFiles();
        verify(metrics).count("storage_s3", "operation", "error");
        verify(timer).stop("error");
        verify(metrics, times(1)).count(any(), any(), any());
        verify(timer, times(1)).stop(any());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1, 8192, MAXIMUM_BYTES})
    void exactLengthUploadsKeepTheInputCallerOwnedAndRemoveStagingFile(long declared) throws Exception {
        respondWithStatusAndDiscardedBody(200);
        GeneratedInput input = new GeneratedInput(declared);
        var stored = storage().put("documents/test.pdf", input, declared, "application/pdf");

        assertThat(input.consumed).isEqualTo(declared);
        assertThat(input.closed).isFalse();
        assertThat(stored.byteSize()).isEqualTo(declared);
        assertThat(requests).hasValue(1);
        assertNoTemporaryFiles();
        verify(metrics).count("storage_s3", "operation", "success");
        verify(timer).stop("success");
        verify(metrics, times(1)).count(any(), any(), any());
        verify(timer, times(1)).stop(any());
    }

    @Test
    void shortInputAndInvalidDeclaredMaximumFailWithoutDispatchOrLeakingFiles() throws Exception {
        var storage = storage();
        GeneratedInput shortInput = new GeneratedInput(1);
        assertThatThrownBy(() -> storage.put("documents/test.pdf", shortInput, 2, "application/pdf"))
                .isInstanceOf(IllegalArgumentException.class);
        GeneratedInput invalidMaximum = new GeneratedInput(MAXIMUM_BYTES + 1);
        assertThatThrownBy(() -> storage.put("documents/test.pdf", invalidMaximum, MAXIMUM_BYTES + 1, "application/pdf"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(invalidMaximum.consumed).isZero();
        assertThat(shortInput.closed).isFalse();
        verifyNoInteractions(client);
        assertNoTemporaryFiles();
    }

    @Test
    void failedHttpUploadsDiscardLargeBodiesRetryTwiceAndRemoveStagingFile() throws Exception {
        respondWithStatusAndDiscardedBody(503);
        GeneratedInput input = new GeneratedInput(3);

        assertThatThrownBy(() -> storage().put("documents/test.pdf", input, 3, "application/pdf"))
                .isInstanceOf(TechnicalFailureException.class).hasMessageContaining("HTTP 503");
        assertThat(requests).hasValue(2);
        assertThat(input.closed).isFalse();
        assertNoTemporaryFiles();
        verify(metrics).count("storage_s3", "operation", "unavailable");
        verify(timer).stop("unavailable");
        verify(metrics, times(1)).count(any(), any(), any());
        verify(timer, times(1)).stop(any());
    }

    @Test
    void readFailureRemovesStagingFileWithoutClosingCallerInput() throws Exception {
        GeneratedInput input = new GeneratedInput(2) {
            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                throw new IOException("synthetic input failure");
            }
        };
        assertThatThrownBy(() -> storage().put("documents/test.pdf", input, 2, "application/pdf"))
                .isInstanceOf(TechnicalFailureException.class);
        assertThat(input.closed).isFalse();
        verifyNoInteractions(client);
        assertNoTemporaryFiles();
    }

    @Test
    void deleteDiscardsLargeResponseBodyWithoutCreatingUploadFiles() throws Exception {
        respondWithStatusAndDiscardedBody(204);
        storage().delete("documents/test.pdf");
        assertThat(requests).hasValue(1);
        assertNoTemporaryFiles();
        verify(metrics).count("storage_s3", "operation", "success");
    }

    @Test
    void rawByteChecksumIsUnchangedByBoundedStaging() throws Exception {
        respondWithStatusAndDiscardedBody(200);
        byte[] bytes = new byte[]{0, 13, 10, (byte) 0xff, 1};
        var stored = storage().put("documents/test.pdf", new ByteArrayInputStream(bytes), bytes.length, "application/pdf");
        assertThat(stored.checksumSha256()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        var request = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).send(request.capture(), any(HttpResponse.BodyHandler.class));
        assertThat(request.getValue().headers().firstValue("x-amz-content-sha256")).contains(stored.checksumSha256());
    }

    @Test
    void getClosesFailedResponseBodiesAndKeepsSuccessfulStreamCallerOwned() throws Exception {
        GeneratedInput failed = new GeneratedInput(1);
        GeneratedInput successful = new GeneratedInput(1);
        HttpResponse<InputStream> first = mock(HttpResponse.class);
        when(first.statusCode()).thenReturn(503);
        when(first.body()).thenReturn(failed);
        HttpResponse<InputStream> second = mock(HttpResponse.class);
        when(second.statusCode()).thenReturn(200);
        when(second.body()).thenReturn(successful);
        doReturn(first, second).when(client).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));

        try (InputStream opened = storage().open("documents/test.pdf")) {
            assertThat(opened).isSameAs(successful);
            assertThat(failed.closed).isTrue();
            assertThat(successful.closed).isFalse();
        }
        assertThat(successful.closed).isTrue();
        verify(client, times(2)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    private S3CompatibleObjectStorageAdapter storage() {
        when(metrics.start(any(), any())).thenReturn(timer);
        var environment = new MockEnvironment().withProperty("nexa.object-storage.endpoint", "http://127.0.0.1:1")
                .withProperty("nexa.object-storage.bucket", "test-private")
                .withProperty("nexa.object-storage.access-key", "test-only-user")
                .withProperty("nexa.object-storage.secret-key", "test-only-secret")
                .withProperty("nexa.object-storage.region", "us-east-1");
        return new S3CompatibleObjectStorageAdapter(environment, metrics, client, temporaryDirectory);
    }

    private void respondWithStatusAndDiscardedBody(int status) throws Exception {
        doAnswer(call -> {
            requests.incrementAndGet();
            HttpRequest request = call.getArgument(0);
            if (request.method().equals("PUT")) {
                try (var files = Files.list(temporaryDirectory)) { assertThat(files.count()).isEqualTo(1); }
            }
            HttpResponse.BodyHandler<?> handler = call.getArgument(1);
            var subscriber = handler.apply(new HttpResponse.ResponseInfo() {
                public int statusCode() { return status; }
                public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (key, value) -> true); }
                public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
            });
            subscriber.onSubscribe(new Flow.Subscription() {
                public void request(long count) { }
                public void cancel() { }
            });
            // Reuse one buffer: verify a multi-megabyte response is discarded, without allocating that payload.
            byte[] body = new byte[8192];
            for (int index = 0; index < 1024; index++) subscriber.onNext(List.of(ByteBuffer.wrap(body)));
            subscriber.onComplete();
            Object retainedBody = subscriber.getBody().toCompletableFuture().get();
            assertThat(retainedBody).as("PUT/DELETE responses retain no body bytes").isNull();
            HttpResponse<Object> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(status);
            when(response.body()).thenReturn(retainedBody);
            return response;
        }).when(client).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    private void assertNoTemporaryFiles() throws IOException {
        try (var files = Files.list(temporaryDirectory)) { assertThat(files.count()).isZero(); }
    }

    private static class GeneratedInput extends InputStream {
        private final long length;
        long consumed;
        boolean closed;
        GeneratedInput(long length) { this.length = length; }
        @Override public int read() {
            if (consumed >= length) return -1;
            consumed++;
            return 97;
        }
        @Override public int read(byte[] bytes, int offset, int count) throws IOException {
            if (consumed >= length) return -1;
            int read = (int) Math.min(count, length - consumed);
            Arrays.fill(bytes, offset, offset + read, (byte) 97);
            consumed += read;
            return read;
        }
        @Override public void close() { closed = true; }
    }
}
