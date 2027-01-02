package com.example.siteops.channel;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

    /**
     * The message of this person that our latest offer of exactly this
     * command answered: what the offer was read from.
     */
    public Optional<UUID> findMessageBehindOffer(UUID orgId, UUID personId, String replyPrefix) {
        return jdbc.sql("""
                SELECT dedupe_key FROM outbound_message
                 WHERE org_id = :orgId AND person_id = :personId AND channel = :channel
                   AND reply_prefix = :prefix
                 ORDER BY created_at DESC, dedupe_key DESC
                 LIMIT 1
                """)
                .param("orgId", orgId)
                .param("personId", personId)
                .param("channel", InboundStore.CHANNEL)
                .param("prefix", replyPrefix)
                .query(String.class)
                .optional()
                .map(ANSWER_KEY::matcher)
                .filter(Matcher::matches)
                .map(answer -> UUID.fromString(answer.group(1)));
    }

    /**
     * The question this person was just asked, when an answer may be typed
     * without quoting it: the last thing we sent them, not longer ago than
     * {@code within}, was our answer to their own message, and that answer
     * asked exactly one thing. A menu asks many things and a notice answers
     * somebody else's message; neither is taken up by whatever comes next.
     */
    public Optional<String> findOpenQuestion(UUID orgId, UUID personId, Duration within) {
        Optional<String> last = jdbc.sql("""
                SELECT dedupe_key FROM outbound_message
                 WHERE org_id = :orgId AND person_id = :personId AND channel = :channel
                   AND created_at >= :since
                   AND NOT EXISTS (SELECT 1 FROM outbound_message later
                                    WHERE later.org_id = :orgId AND later.person_id = :personId
                                      AND later.channel = :channel
                                      AND later.created_at > outbound_message.created_at)
                 ORDER BY dedupe_key DESC
                 LIMIT 1
                """)
                .param("orgId", orgId)
                .param("personId", personId)
                .param("channel", InboundStore.CHANNEL)
                .param("since", OffsetDateTime.now(clock).minus(within))
                .query(String.class)
                .optional();
        if (last.isEmpty()) {
            return Optional.empty();
        }
        Matcher answer = ANSWER_KEY.matcher(last.get());
        if (!answer.matches()) {
            return Optional.empty();
        }
        UUID answered = UUID.fromString(answer.group(1));
        boolean theirOwn = jdbc.sql("""
                SELECT COUNT(*) FROM inbound_message
                 WHERE id = :id AND org_id = :orgId AND person_id = :personId
                """)
                .param("id", answered)
                .param("orgId", orgId)
                .param("personId", personId)
                .query(Long.class)
                .single() == 1;
        if (!theirOwn) {
            return Optional.empty();
        }
        List<String> asked = jdbc.sql("""
                SELECT reply_prefix FROM outbound_message
                 WHERE org_id = :orgId AND person_id = :personId AND channel = :channel
                   AND dedupe_key LIKE :answer AND reply_prefix IS NOT NULL
                """)
                .param("orgId", orgId)
                .param("personId", personId)
                .param("channel", InboundStore.CHANNEL)
                .param("answer", "reply:" + answered + ":%")
                .query(String.class)
                .list();
        return asked.size() == 1 ? Optional.of(asked.get(0)) : Optional.empty();
    }

    /** What we wrote to this person lately, newest first. */
    public List<InboundStore.Said> recentTo(UUID orgId, UUID personId, Instant since, int limit) {
        return jdbc.sql("""
                SELECT created_at, body FROM outbound_message
                 WHERE org_id = :orgId AND person_id = :personId AND channel = :channel
                   AND created_at >= :since
                 ORDER BY created_at DESC
                 LIMIT :limit
                """)
                .param("orgId", orgId)
                .param("personId", personId)
                .param("channel", InboundStore.CHANNEL)
                .param("since", OffsetDateTime.ofInstant(since, java.time.ZoneOffset.UTC))
                .param("limit", limit)
                .query((rs, row) -> new InboundStore.Said(rs.getTimestamp(1).toInstant(), false, rs.getString(2)))
                .list();
    }

    /** The key {@link InboundProcessor} gives to each part of an answer to a received message. */
    private static final Pattern ANSWER_KEY = Pattern.compile("reply:([0-9a-fA-F-]{36}):\\d+");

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
