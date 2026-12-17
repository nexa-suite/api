package com.nexa.api.businessdocuments.infrastructure.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class ClamAvVerdictTests {
    @Test
    void classifiesTerminatedStreamVerdicts() throws IOException {
        assertThat(read("stream: OK\0")).isEqualTo("CLEAN");
        assertThat(read("stream: Test-Signature FOUND\0")).isEqualTo("MALWARE_SIGNATURE");
        assertThat(read("stream: Scan failed ERROR\0")).isEqualTo("MALWARE_SCAN_REJECTED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\0", "stream: OK", "stream: OK\n", "stream: OK\0\0"})
    void rejectsIncompleteOrExtraFraming(String reply) throws IOException {
        assertThat(read(reply)).isEqualTo("MALFORMED_SCANNER_RESPONSE");
    }

    @Test
    void stopsWhenTheVerdictExceedsTheByteLimit() throws IOException {
        var input = new ByteArrayInputStream(("X".repeat(1024) + "ab\0").getBytes(StandardCharsets.US_ASCII));

        assertThat(ClamAvContentScannerAdapter.readVerdict(input)).isEqualTo("MALFORMED_SCANNER_RESPONSE");
        assertThat(input.available()).isEqualTo(2);
    }

    private static String read(String reply) throws IOException {
        return ClamAvContentScannerAdapter.readVerdict(new ByteArrayInputStream(reply.getBytes(StandardCharsets.US_ASCII)));
    }
}
