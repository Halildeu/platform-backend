package com.example.siteops.channel;

import com.example.siteops.service.Person;
import com.example.siteops.service.PersonDirectory;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Decides who sent a message. Only active people of the configured
 * organisation's directory are ever recognised; everybody else is a stranger
 * and gets no answer.
 */
@Component
public class SenderResolver {

    private final WahaProperties properties;
    private final PersonDirectory people;
    private final ChannelIdentityStore identities;
    private final MessagingGateway gateway;

    public SenderResolver(WahaProperties properties, PersonDirectory people,
            ChannelIdentityStore identities, MessagingGateway gateway) {
        this.properties = properties;
        this.people = people;
        this.identities = identities;
        this.gateway = gateway;
    }

    public Optional<Person> resolve(String chatId) {
        UUID orgId = properties.orgId();
        Optional<ChannelIdentityStore.Match> remembered = identities.find(chatId);
        if (remembered.isPresent()) {
            ChannelIdentityStore.Match match = remembered.get();
            Optional<Person> person = match.orgId().equals(orgId)
                    ? people.find(orgId, match.personId())
                    : Optional.empty();
            // Honour the memory only while it still describes the directory:
            // same person, still active, still on the phone the match was made from.
            if (person.isPresent() && person.get().active() && person.get().phone().equals(match.phone())) {
                return person;
            }
            identities.forget(chatId);
        }
        Optional<String> phone = gateway.phoneOf(chatId);
        if (phone.isEmpty()) {
            return Optional.empty();
        }
        Optional<Person> person = findByPhone(orgId, phone.get()).filter(Person::active);
        person.ifPresent(p -> identities.remember(chatId, orgId, p.id(), p.phone()));
        return person;
    }

    private Optional<Person> findByPhone(UUID orgId, String phone) {
        try {
            return people.findByPhone(orgId, phone);
        } catch (IllegalArgumentException notANumber) {
            return Optional.empty();
        }
    }
}
