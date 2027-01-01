package com.example.siteops.channel;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ChannelIdentityStore {

    /** A remembered match: this chat address was this person, reached on this phone. */
    public record Match(UUID orgId, UUID personId, String phone) {
    }

    private final JdbcClient jdbc;
    private final Clock clock;

    public ChannelIdentityStore(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Optional<Match> find(String chatId) {
        return jdbc.sql("""
                SELECT org_id, person_id, phone FROM channel_identity
                 WHERE channel = :channel AND chat_id = :chatId
                """)
                .param("channel", InboundStore.CHANNEL)
                .param("chatId", chatId)
                .query((rs, row) -> new Match(
                        rs.getObject("org_id", UUID.class),
                        rs.getObject("person_id", UUID.class),
                        rs.getString("phone")))
                .optional();
    }

    public void remember(String chatId, UUID orgId, UUID personId, String phone) {
        forget(chatId);
        jdbc.sql("""
                INSERT INTO channel_identity (id, org_id, person_id, channel, chat_id, phone, created_at)
                VALUES (:id, :orgId, :personId, :channel, :chatId, :phone, :now)
                ON CONFLICT DO NOTHING
                """)
                .param("id", UUID.randomUUID())
                .param("orgId", orgId)
                .param("personId", personId)
                .param("channel", InboundStore.CHANNEL)
                .param("chatId", chatId)
                .param("phone", phone)
                .param("now", OffsetDateTime.now(clock))
                .update();
    }

    public void forget(String chatId) {
        jdbc.sql("DELETE FROM channel_identity WHERE channel = :channel AND chat_id = :chatId")
                .param("channel", InboundStore.CHANNEL)
                .param("chatId", chatId)
                .update();
    }
}
