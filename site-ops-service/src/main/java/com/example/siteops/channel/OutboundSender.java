package com.example.siteops.channel;

import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Sends what is queued, one message at a time with a pause in between. A
 * failed send stays queued and is retried later with a growing wait.
 *
 * <p>A crash between the provider accepting a message and us recording it
 * means that one message is sent again on restart: delivery is at least once.
 */
@Component
public class OutboundSender {

    static final String PICTURE_UNAVAILABLE = "\n(Fotoğraf WhatsApp'tan alınamadı.)";

    private static final int BATCH = 10;
    private static final Logger log = LoggerFactory.getLogger(OutboundSender.class);

    private final OutboundStore outbound;
    private final MessagingGateway gateway;
    private final WahaProperties properties;

    public OutboundSender(OutboundStore outbound, MessagingGateway gateway, WahaProperties properties) {
        this.outbound = outbound;
        this.gateway = gateway;
        this.properties = properties;
    }

    /** @return how many messages were sent */
    public int runOnce() {
        List<OutboundMessage> due = outbound.findDue(BATCH);
        int sent = 0;
        for (OutboundMessage message : due) {
            if (sent > 0 && !pause()) {
                break;
            }
            try {
                Optional<String> providerId = send(message);
                outbound.markSent(message.id(), providerId.orElse(null));
                sent++;
            } catch (RuntimeException e) {
                log.warn("outbound message {} failed (attempt {}): {}",
                        message.id(), message.attempts() + 1, e.getClass().getSimpleName());
                outbound.recordFailure(message, FailureSummary.of(e));
            }
        }
        return sent;
    }

    /**
     * A message with a picture asks the provider for it first. When the
     * provider has none to give, the words still go out, saying so: the
     * person is told a picture exists rather than left waiting for it.
     */
    private Optional<String> send(OutboundMessage message) {
        if (message.picture() == null) {
            return gateway.sendText(message.chatId(), message.body(), message.replyToProviderId());
        }
        Optional<ReceivedPicture> picture = gateway.fetchPicture(message.picture());
        if (picture.isEmpty()) {
            log.warn("outbound message {}: the provider has no picture to give", message.id());
            return gateway.sendText(message.chatId(), message.body() + PICTURE_UNAVAILABLE, null);
        }
        return gateway.sendPicture(message.chatId(), picture.get(), message.body());
    }

    private boolean pause() {
        long millis = properties.sendGap() == null ? 0 : properties.sendGap().toMillis();
        if (millis <= 0) {
            return true;
        }
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
