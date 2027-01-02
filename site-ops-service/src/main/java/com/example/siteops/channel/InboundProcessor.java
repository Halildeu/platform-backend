package com.example.siteops.channel;

import com.example.siteops.conversation.MessageReader;
import com.example.siteops.conversation.Reading;
import com.example.siteops.conversation.ReadingRequest;
import com.example.siteops.conversation.ConversationHandler;
import com.example.siteops.conversation.Outgoing;
import com.example.siteops.service.Person;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Takes stored messages one by one: who sent it, what do they want, what do
 * we answer. Whatever the message changes and the replies it produces are
 * committed together with marking it handled, so a crash in the middle means
 * the message is simply handled again from the start, never half.
 */
@Component
public class InboundProcessor {

    private static final int BATCH = 20;
    private static final Logger log = LoggerFactory.getLogger(InboundProcessor.class);

    private final InboundStore inbound;
    private final OutboundStore outbound;
    private final SenderResolver senders;
    private final ConversationHandler conversation;
    private final WahaProperties properties;
    private final MessagingGateway gateway;
    private final MessageReader reader;
    private final TransactionTemplate transaction;

    public InboundProcessor(InboundStore inbound, OutboundStore outbound, SenderResolver senders,
            ConversationHandler conversation, WahaProperties properties, MessagingGateway gateway,
            MessageReader reader, PlatformTransactionManager transactionManager) {
        this.reader = reader;
        this.properties = properties;
        this.gateway = gateway;
        this.inbound = inbound;
        this.outbound = outbound;
        this.senders = senders;
        this.conversation = conversation;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** @return how many messages were looked at */
    public int runOnce() {
        List<InboundMessage> due = inbound.findDue(BATCH);
        for (InboundMessage message : due) {
            try {
                handle(message);
            } catch (RuntimeException e) {
                // Never the message text: it is somebody's conversation.
                log.warn("inbound message {} failed (attempt {}): {}",
                        message.id(), message.attempts() + 1, e.getClass().getSimpleName());
                inbound.recordFailure(message, FailureSummary.of(e));
            }
        }
        return due.size();
    }

    /** Where a person is written to when they did not write first: their own number. */
    public static String directChat(Person person) {
        return person.phone() + "@c.us";
    }

    /**
     * A number outside the directory. What it wrote is never kept in the
     * inbox; when requests from such numbers are taken, the words live on
     * only as the request. The number itself is never written to.
     */
    private void fromStranger(InboundMessage message) {
        if (!conversation.acceptsStrangers() || properties.orgId() == null) {
            inbound.markUnknownSender(message.id());
            return;
        }
        // May call the provider, so it stays outside the database transaction.
        Optional<String> phone = gateway.phoneOf(message.chatId());
        transaction.executeWithoutResult(status -> {
            List<Outgoing> results = conversation.handleStranger(properties.orgId(), message, phone);
            for (int part = 0; part < results.size(); part++) {
                Outgoing result = results.get(part);
                String key = result.dedupeKey() != null ? result.dedupeKey() : "reply:" + message.id() + ":" + part;
                if (result.chat() != null) {
                    // Word to the number itself, quoting what it wrote when it is the answer to that.
                    outbound.enqueue(properties.orgId(), null, result.chat(), result.text(),
                            result.chat().equals(message.chatId()) ? message.providerMessageId() : null,
                            key, null, null, null);
                    continue;
                }
                if (result.to() == null) {
                    continue;
                }
                outbound.enqueue(result.to().orgId(), result.to().id(), directChat(result.to()),
                        result.text(), null, key, result.taskId(), result.picture(), result.replyPrefix());
            }
            if (!inbound.markUnknownSender(message.id())) {
                // Somebody else finished it first; undo what this attempt recorded.
                status.setRollbackOnly();
            }
        });
    }

    /** A reader that fails is a reader that said nothing. */
    private Optional<Reading> read(ReadingRequest request) {
        try {
            return reader.read(request);
        } catch (RuntimeException e) {
            log.warn("reading failed: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private void handle(InboundMessage message) {
        // May call the provider, so it stays outside the database transaction.
        Optional<Person> sender = senders.resolve(message.chatId());
        if (sender.isEmpty()) {
            fromStranger(message);
            return;
        }
        Person person = sender.get();
        // Takes seconds and leaves the service, so it too stays outside the transaction.
        Optional<ReadingRequest> wanted = conversation.wantsReading(person, message);
        if (wanted.isEmpty()) {
            // Answered by the rules. Only when that answer would merely ask the
            // writer the same thing again is it held back and a reader asked.
            wanted = transaction.execute(status -> {
                List<Outgoing> results = conversation.handle(person, message);
                Optional<ReadingRequest> stalled = conversation.stalledOn(person, message, results);
                if (stalled.isPresent()) {
                    status.setRollbackOnly();
                } else {
                    finish(status, person, message, results);
                }
                return stalled;
            });
            if (wanted == null || wanted.isEmpty()) {
                return;
            }
        }
        Optional<Reading> reading = wanted.flatMap(this::read);
        transaction.executeWithoutResult(status -> finish(status, person, message,
                reading.map(read -> conversation.handleRead(person, message, read))
                        .orElseGet(() -> conversation.handle(person, message))));
    }

    private void finish(TransactionStatus status, Person person,
            InboundMessage message, List<Outgoing> results) {
        for (int part = 0; part < results.size(); part++) {
            Outgoing result = results.get(part);
            String key = result.dedupeKey() != null ? result.dedupeKey() : "reply:" + message.id() + ":" + part;
            if (result.chat() != null) {
                // Word to a number outside the directory about the request it left.
                outbound.enqueue(person.orgId(), null, result.chat(), result.text(), null, key, null, null, null);
            } else if (result.to() == null) {
                // The answer goes back on the chat the message came from, quoting it.
                outbound.enqueue(person.orgId(), person.id(), message.chatId(), result.text(),
                        message.providerMessageId(), key, result.taskId(), result.picture(),
                        result.replyPrefix());
            } else {
                outbound.enqueue(result.to().orgId(), result.to().id(), directChat(result.to()),
                        result.text(), null, key, result.taskId(), result.picture(),
                        result.replyPrefix());
            }
        }
        if (!inbound.markHandled(message.id(), person.orgId(), person.id())) {
            // Somebody else finished it first; undo what this attempt queued.
            status.setRollbackOnly();
        }
    }
}
