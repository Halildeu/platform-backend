package com.example.siteops.channel;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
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
            String replyToProviderId, String dedupeKey, UUID taskId) {
        enqueue(orgId, personId, chatId, body, replyToProviderId, dedupeKey, taskId, null, null);
    }

    /**
     * As above, with a received picture to show: the text becomes the line
     * under it. Only where the picture is, is stored.
     */
    public void enqueue(UUID orgId, UUID personId, String chatId, String body,
            String replyToProviderId, String dedupeKey, UUID taskId, PictureRef picture) {
        enqueue(orgId, personId, chatId, body, replyToProviderId, dedupeKey, taskId, picture, null);
    }

    /**
     * As above; {@code replyPrefix} is the start of the command a reply to
     * this message completes.
     */
    public void enqueue(UUID orgId, UUID personId, String chatId, String body,
            String replyToProviderId, String dedupeKey, UUID taskId, PictureRef picture, String replyPrefix) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        jdbc.sql("""
                INSERT INTO outbound_message (id, org_id, person_id, channel, chat_id, body,
                                              reply_to_provider_id, dedupe_key, task_id,
                                              relay_chat_id, relay_provider_message_id, reply_prefix,
                                              status, attempts, next_attempt_at, created_at)
                VALUES (:id, :orgId, :personId, :channel, :chatId, :body,
                        :replyTo, :dedupeKey, :taskId,
                        :relayChatId, :relayMessageId, :replyPrefix, 'PENDING', 0, :now, :now)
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
                .param("taskId", taskId)
                .param("relayChatId", picture == null ? null : picture.chatId())
                .param("relayMessageId", picture == null ? null : picture.providerMessageId())
                .param("replyPrefix", replyPrefix)
                .param("now", now)
                .update();
    }

    /**
     * The task a message we sent to this person was about, given the id the
     * provider quotes when somebody answers it. Providers quote either the
     * full id or only its last part, so both are matched; the person is part
     * of the key so that nobody reaches a task through a message sent to
     * somebody else.
     */
    public Optional<UUID> findTaskOfSentMessage(UUID orgId, UUID personId, String quotedId) {
        return ofSentMessage("task_id", orgId, personId, quotedId, rs -> rs.getObject(1, UUID.class));
    }

    /**
     * What a message we sent to this person offered or asked for: the start
     * of the command a reply to it completes. Same matching, same person-only
     * rule as {@link #findTaskOfSentMessage}.
     */
    public Optional<String> findReplyPrefix(UUID orgId, UUID personId, String quotedId) {
        return ofSentMessage("reply_prefix", orgId, personId, quotedId, rs -> rs.getString(1));
    }

    private interface Column<T> {
        T read(java.sql.ResultSet rs) throws java.sql.SQLException;
    }

    /** {@code column} is one of two names written in this class, never input. */
    private <T> Optional<T> ofSentMessage(String column, UUID orgId, UUID personId, String quotedId,
            Column<T> reader) {
        if (quotedId == null || quotedId.isBlank()) {
            return Optional.empty();
        }
        String last = quotedId.substring(quotedId.lastIndexOf('_') + 1);
        boolean plain = last.matches("[A-Za-z0-9]{8,}");
        return jdbc.sql("""
                SELECT %s FROM outbound_message
                 WHERE org_id = :orgId AND person_id = :personId AND channel = :channel
                   AND %s IS NOT NULL
                   AND (provider_message_id = :quoted
                        OR (:plain = TRUE AND (provider_message_id = :last
                                               OR provider_message_id LIKE :suffix)))
                 ORDER BY created_at DESC
                 LIMIT 1
                """.formatted(column, column))
                .param("orgId", orgId)
                .param("personId", personId)
                .param("channel", InboundStore.CHANNEL)
                .param("quoted", quotedId)
                .param("plain", plain)
                .param("last", last)
                .param("suffix", "%\\_" + last)
                .query((rs, row) -> reader.read(rs))
                .optional();
    }

    public List<OutboundMessage> findDue(int limit) {
        return jdbc.sql("""
                SELECT id, chat_id, body, reply_to_provider_id, attempts,
                       relay_chat_id, relay_provider_message_id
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
                        rs.getInt("attempts"),
                        rs.getString("relay_chat_id") == null ? null : new PictureRef(
                                rs.getString("relay_chat_id"), rs.getString("relay_provider_message_id"))))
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
