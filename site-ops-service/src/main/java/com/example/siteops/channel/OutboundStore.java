package com.example.siteops.channel;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OutboundStore {

    static final int MAX_ATTEMPTS = 6;

    private final JdbcClient jdbc;
    private final Clock clock;

    public OutboundStore(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Queues a message for a person. A second call with the same dedupe key
     * queues nothing.
     */
    public void enqueue(UUID orgId, UUID personId, String chatId, String body,
            String replyToProviderId, String dedupeKey) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        jdbc.sql("""
                INSERT INTO outbound_message (id, org_id, person_id, channel, chat_id, body,
                                              reply_to_provider_id, dedupe_key, status, attempts,
                                              next_attempt_at, created_at)
                VALUES (:id, :orgId, :personId, :channel, :chatId, :body,
                        :replyTo, :dedupeKey, 'PENDING', 0, :now, :now)
                ON CONFLICT DO NOTHING
                """)
                .param("id", UUID.randomUUID())
                .param("orgId", orgId)
                .param("personId", personId)
                .param("channel", InboundStore.CHANNEL)
                .param("chatId", chatId)
                .param("body", body)
                .param("replyTo", replyToProviderId)
                .param("dedupeKey", dedupeKey)
                .param("now", now)
                .update();
    }

    public List<OutboundMessage> findDue(int limit) {
        return jdbc.sql("""
                SELECT id, chat_id, body, reply_to_provider_id, attempts
                  FROM outbound_message
                 WHERE status = 'PENDING' AND next_attempt_at <= :now
                 ORDER BY created_at, id
                 LIMIT :limit
                """)
                .param("now", OffsetDateTime.now(clock))
                .param("limit", limit)
                .query((rs, row) -> new OutboundMessage(
                        rs.getObject("id", UUID.class),
                        rs.getString("chat_id"),
                        rs.getString("body"),
                        rs.getString("reply_to_provider_id"),
                        rs.getInt("attempts")))
                .list();
    }

    public void markSent(UUID id, String providerMessageId) {
        jdbc.sql("""
                UPDATE outbound_message
                   SET status = 'SENT', sent_at = :now, provider_message_id = :providerId, last_error = NULL
                 WHERE id = :id AND status = 'PENDING'
                """)
                .param("now", OffsetDateTime.now(clock))
                .param("providerId", providerMessageId)
                .param("id", id)
                .update();
    }

    /** Records a failed send and schedules the next try, doubling the wait each time. */
    public void recordFailure(OutboundMessage message, String error) {
        int attempts = message.attempts() + 1;
        boolean giveUp = attempts >= MAX_ATTEMPTS;
        Duration wait = Duration.ofSeconds(30L << Math.min(attempts - 1, 10));
        jdbc.sql("""
                UPDATE outbound_message
                   SET attempts = :attempts, status = :status, next_attempt_at = :next, last_error = :error
                 WHERE id = :id AND status = 'PENDING'
                """)
                .param("attempts", attempts)
                .param("status", giveUp ? "FAILED" : "PENDING")
                .param("next", OffsetDateTime.now(clock).plus(wait))
                .param("error", InboundStore.truncate(error))
                .param("id", message.id())
                .update();
    }
}
