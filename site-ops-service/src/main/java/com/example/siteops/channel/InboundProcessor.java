package com.example.siteops.channel;

import com.example.siteops.conversation.ConversationHandler;
import com.example.siteops.service.Person;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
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
    private final TransactionTemplate transaction;

    public InboundProcessor(InboundStore inbound, OutboundStore outbound, SenderResolver senders,
            ConversationHandler conversation, PlatformTransactionManager transactionManager) {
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
                inbound.recordFailure(message, e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        return due.size();
    }

    private void handle(InboundMessage message) {
        // May call the provider, so it stays outside the database transaction.
        Optional<Person> sender = senders.resolve(message.chatId());
        if (sender.isEmpty()) {
            inbound.markUnknownSender(message.id());
            return;
        }
        Person person = sender.get();
        transaction.executeWithoutResult(status -> {
            List<String> replies = conversation.handle(person, message);
            for (int part = 0; part < replies.size(); part++) {
                outbound.enqueue(person.orgId(), person.id(), message.chatId(), replies.get(part),
                        message.providerMessageId(), "reply:" + message.id() + ":" + part);
            }
            if (!inbound.markHandled(message.id(), person.orgId(), person.id())) {
                // Somebody else finished it first; undo what this attempt queued.
                status.setRollbackOnly();
            }
        });
    }
}
