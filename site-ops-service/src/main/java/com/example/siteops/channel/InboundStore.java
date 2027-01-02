package com.example.siteops.channel;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class InboundStore {

    public static final String CHANNEL = "WHATSAPP";
    /** After this many failed tries a message is set aside for a person to look at. */
    static final int MAX_ATTEMPTS = 8;
    private static final int MAX_BODY_CHARS = 8000;

    private final JdbcClient jdbc;
    private final Clock clock;

    public InboundStore(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Stores a message unless one with the same provider id is already there.
     *
     * @return true when this call stored it
     */
    public boolean insertIfNew(
            String providerMessageId, String chatId, String body,
            String mediaUrl, String mediaMime, boolean hasMedia, String replyToProviderId, Instant sentAt) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        String stored = body != null && body.length() > MAX_BODY_CHARS ? body.substring(0, MAX_BODY_CHARS) : body;
        int rows = jdbc.sql("""
                INSERT INTO inbound_message (id, channel, provider_message_id, chat_id, body, media_url,
                                             media_mime, has_media, reply_to_provider_id, sent_at,
                                             received_at, status, attempts, next_attempt_at)
                VALUES (:id, :channel, :providerMessageId, :chatId, :body, :mediaUrl,
                        :mediaMime, :hasMedia, :replyTo, :sentAt, :now, 'NEW', 0, :now)
                ON CONFLICT DO NOTHING
                """)
                .param("id", UUID.randomUUID())
                .param("channel", CHANNEL)
                .param("providerMessageId", providerMessageId)
                .param("chatId", chatId)
                .param("body", stored)
                .param("mediaUrl", mediaUrl)
                .param("mediaMime", mediaMime)
                .param("hasMedia", hasMedia)
                .param("replyTo", replyToProviderId)
                .param("sentAt", OffsetDateTime.ofInstant(sentAt, ZoneOffset.UTC))
                .param("now", now)
                .update();
        return rows == 1;
    }

    /** Messages ready to be handled, oldest first. */
    public List<InboundMessage> findDue(int limit) {
        return jdbc.sql("""
                SELECT id, provider_message_id, chat_id, body, media_url, media_mime,
                       reply_to_provider_id, has_media, attempts
                  FROM inbound_message
                 WHERE status = 'NEW' AND next_attempt_at <= :now
                 ORDER BY received_at, id
                 LIMIT :limit
                """)
                .param("now", OffsetDateTime.now(clock))
                .param("limit", limit)
                .query((rs, row) -> new InboundMessage(
                        rs.getObject("id", UUID.class),
                        rs.getString("provider_message_id"),
                        rs.getString("chat_id"),
                        rs.getString("body"),
                        rs.getString("media_url"),
                        rs.getString("media_mime"),
                        rs.getString("reply_to_provider_id"),
                        rs.getBoolean("has_media"),
                        rs.getInt("attempts")))
                .list();
    }

    /** @return false when the message was no longer waiting (already handled elsewhere) */
    public boolean markHandled(UUID id, UUID orgId, UUID personId) {
        return jdbc.sql("""
                UPDATE inbound_message
                   SET status = 'HANDLED', org_id = :orgId, person_id = :personId,
                       handled_at = :now, last_error = NULL
                 WHERE id = :id AND status = 'NEW'
                """)
                .param("orgId", orgId)
                .param("personId", personId)
                .param("now", OffsetDateTime.now(clock))
                .param("id", id)
                .update() == 1;
    }

    /**
     * Sets aside a message from somebody who is not in the directory, and
     * drops what they wrote. The number is not a dedicated one by nature:
     * whoever writes to it, a wrong number or a private contact of whoever
     * holds the phone, has not agreed to anything. What stays is that a
     * message arrived, from which address and when.
     */
    public boolean markUnknownSender(UUID id) {
        return jdbc.sql("""
                UPDATE inbound_message
                   SET status = 'UNKNOWN_SENDER', handled_at = :now, body = NULL, media_url = NULL,
                       media_mime = NULL, reply_to_provider_id = NULL, has_media = FALSE
                 WHERE id = :id AND status = 'NEW'
                """)
                .param("now", OffsetDateTime.now(clock))
                .param("id", id)
                .update() == 1;
    }

    /** A photo or file a person sent that neither backs a report nor shows a task yet. */
    public record UnusedMedia(String providerMessageId, String mimeType) {
    }

    /** The picture one message of this person carried, if it carried one. */
    public Optional<UnusedMedia> findPictureOf(UUID orgId, UUID personId, UUID messageId) {
        return jdbc.sql("""
                SELECT provider_message_id, media_mime FROM inbound_message
                 WHERE id = :id AND org_id = :orgId AND person_id = :personId
                   AND has_media = TRUE AND LOWER(media_mime) LIKE 'image/%'
                """)
                .param("id", messageId)
                .param("orgId", orgId)
                .param("personId", personId)
                .query((rs, row) -> new UnusedMedia(rs.getString(1), rs.getString(2)))
                .optional();
    }

    /**
     * Photos and files this person sent since the given moment that no report
     * uses yet, oldest first. Voice notes are left out: they show nothing.
     */
    public List<UnusedMedia> findUnusedMedia(UUID orgId, UUID personId, Instant since) {
        return jdbc.sql("""
                SELECT m.provider_message_id, m.media_mime
                  FROM inbound_message m
                 WHERE m.org_id = :orgId AND m.person_id = :personId AND m.status = 'HANDLED'
                   AND m.has_media = TRUE AND m.received_at >= :since
                   AND (m.media_mime IS NULL OR LOWER(m.media_mime) NOT LIKE 'audio/%')
                   AND NOT EXISTS (SELECT 1 FROM task_message_evidence e
                                    WHERE e.channel = m.channel
                                      AND e.provider_message_id = m.provider_message_id)
                   AND NOT EXISTS (SELECT 1 FROM task_guide_picture g
                                    WHERE g.channel = m.channel
                                      AND g.provider_message_id = m.provider_message_id)
                 ORDER BY m.received_at, m.id
                """)
                .param("orgId", orgId)
                .param("personId", personId)
                .param("since", OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
                .query((rs, row) -> new UnusedMedia(rs.getString(1), rs.getString(2)))
                .list();
    }

    /** Something written on the line, and when. */
    public record Said(Instant at, boolean byPerson, String body) {
    }

    /** What this person wrote lately, newest first, leaving out one message. */
    public List<Said> recentFrom(UUID orgId, UUID personId, Instant since, UUID except, int limit) {
        return jdbc.sql("""
                SELECT received_at, body FROM inbound_message
                 WHERE org_id = :orgId AND person_id = :personId AND channel = :channel
                   AND received_at >= :since AND id <> :except
                   AND body IS NOT NULL AND body <> ''
                 ORDER BY received_at DESC
                 LIMIT :limit
                """)
                .param("orgId", orgId)
                .param("personId", personId)
                .param("channel", CHANNEL)
                .param("since", OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
                .param("except", except)
                .param("limit", limit)
                .query((rs, row) -> new Said(rs.getTimestamp(1).toInstant(), true, rs.getString(2)))
                .list();
    }

    /** Records a failed try and schedules the next one, doubling the wait each time. */
    public void recordFailure(InboundMessage message, String error) {
        int attempts = message.attempts() + 1;
        boolean giveUp = attempts >= MAX_ATTEMPTS;
        Duration wait = Duration.ofSeconds(10L << Math.min(attempts - 1, 10));
        jdbc.sql("""
                UPDATE inbound_message
                   SET attempts = :attempts, status = :status, next_attempt_at = :next, last_error = :error
                 WHERE id = :id AND status = 'NEW'
                """)
                .param("attempts", attempts)
                .param("status", giveUp ? "FAILED" : "NEW")
                .param("next", OffsetDateTime.now(clock).plus(wait))
                .param("error", truncate(error))
                .param("id", message.id())
                .update();
    }

    static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() > 500 ? text.substring(0, 500) : text;
    }

    /** A picture that shows what is to be done on a task, and the words put with it. */
    public record GuidePicture(PictureRef picture, String note) {
    }

    /** The pictures put on a task to show what is to be done, in the order they were put there. */
    public List<GuidePicture> findGuidePictures(UUID orgId, UUID taskId) {
        return jdbc.sql("""
                SELECT i.chat_id, g.provider_message_id, g.note
                  FROM task_guide_picture g
                  JOIN inbound_message i
                    ON i.channel = g.channel AND i.provider_message_id = g.provider_message_id
                 WHERE g.org_id = :orgId AND g.task_id = :taskId
                   AND (g.mime_type IS NULL OR LOWER(g.mime_type) LIKE 'image/%')
                 ORDER BY g.created_at, i.received_at, g.provider_message_id
                """)
                .param("orgId", orgId)
                .param("taskId", taskId)
                .query((rs, row) -> new GuidePicture(new PictureRef(rs.getString(1), rs.getString(2)), rs.getString(3)))
                .list();
    }

    /**
     * The pictures of a task's latest completion report, in the order they
     * arrived, as the messages they arrived in. Pictures of an earlier report that was sent
     * back are not part of what is being decided on and are left out.
     */
    public List<PictureRef> findReportPictures(UUID orgId, UUID taskId) {
        return jdbc.sql("""
                SELECT i.chat_id, e.provider_message_id
                  FROM task_message_evidence e
                  JOIN inbound_message i
                    ON i.channel = e.channel AND i.provider_message_id = e.provider_message_id
                 WHERE e.org_id = :orgId AND e.task_id = :taskId
                   AND e.event_id = (SELECT r.id FROM task_event r
                                      WHERE r.org_id = :orgId AND r.task_id = :taskId
                                        AND r.event_type = 'DONE_REPORTED'
                                      ORDER BY r.created_at DESC, r.id DESC
                                      LIMIT 1)
                   AND (e.mime_type IS NULL OR LOWER(e.mime_type) LIKE 'image/%')
                 ORDER BY i.received_at, i.provider_message_id
                """)
                .param("orgId", orgId)
                .param("taskId", taskId)
                .query((rs, row) -> new PictureRef(rs.getString(1), rs.getString(2)))
                .list();
    }
}
