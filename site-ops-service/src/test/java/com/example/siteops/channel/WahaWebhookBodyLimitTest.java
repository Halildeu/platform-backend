package com.example.siteops.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * A caller that does not declare a length (chunked transfer) must still be
 * cut off at the limit, and nobody unauthenticated gets the body read at all
 * when a cheaper refusal applies.
 */
class WahaWebhookBodyLimitTest {

    private final InboundStore inbound = mock(InboundStore.class);

    private WahaWebhookController controller(boolean enabled) {
        WahaProperties properties = new WahaProperties(enabled, "http://waha.test", "synthetic-api-key",
                "saha", "synthetic-webhook-key", UUID.randomUUID(), Duration.ZERO);
        return new WahaWebhookController(properties, inbound, new ObjectMapper(), Clock.systemUTC());
    }

    /** An endless body with no declared length, counting how much of it is consumed. */
    private static MockHttpServletRequest endlessRequest(AtomicLong consumed) {
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                consumed.incrementAndGet();
                return ' ';
            }

            @Override
            public int read(byte[] buffer, int offset, int length) {
                consumed.addAndGet(length);
                java.util.Arrays.fill(buffer, offset, offset + length, (byte) ' ');
                return length;
            }
        };
        return new MockHttpServletRequest() {
            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public jakarta.servlet.ServletInputStream getInputStream() {
                return new DelegatingServletInputStream(endless);
            }
        };
    }

    @Test
    void anEndlessBodyWithoutADeclaredLengthIsReadOnlyUpToTheLimit() throws IOException {
        AtomicLong consumed = new AtomicLong();

        var response = controller(true).receive(endlessRequest(consumed), "00", "sha512");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(consumed.get()).isEqualTo(WahaWebhookController.MAX_BODY_BYTES + 1L);
        verifyNoInteractions(inbound);
    }

    @Test
    void withoutASignatureHeaderTheBodyIsNotReadAtAll() throws IOException {
        AtomicLong consumed = new AtomicLong();

        var response = controller(true).receive(endlessRequest(consumed), null, "sha512");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(consumed.get()).isZero();
    }

    @Test
    void whileTheChannelIsOffTheBodyIsNotReadAtAll() throws IOException {
        AtomicLong consumed = new AtomicLong();

        var response = controller(false).receive(endlessRequest(consumed), "00", "sha512");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(consumed.get()).isZero();
    }

    @Test
    void aSmallUnsignedBodyIsRefusedAfterTheCheck() throws IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent("{}".getBytes());

        var response = controller(true).receive(request, "00", "sha512");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(inbound);
    }
}
