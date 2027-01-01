package com.example.siteops.channel;

import com.example.siteops.conversation.TaskConversation;
import com.example.siteops.service.Person;
import com.example.siteops.service.PersonDirectory;
import com.example.siteops.service.TaskRepository;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The morning summary: once a working day, everybody with something waiting
 * on them is told what it is. Nobody with nothing waiting is written to.
 *
 * <p>Asked every minute, it answers "is it time, and has this person had
 * theirs today" from stored state, so a restart neither skips a morning nor
 * sends one twice. After the window it stays silent: a service that was down
 * all morning does not write to people at night.
 */
@Component
public class DailyDigest {

    private final WahaProperties properties;
    private final TaskRepository tasks;
    private final PersonDirectory people;
    private final TaskConversation conversation;
    private final OutboundStore outbound;
    private final Clock clock;
    private final ZoneId zone;
    private final boolean enabled;
    private final LocalTime from;
    private final Duration window;
    private final Set<DayOfWeek> days;

    public DailyDigest(WahaProperties properties, TaskRepository tasks, PersonDirectory people,
            TaskConversation conversation, OutboundStore outbound, Clock clock,
            @Value("${site-ops.zone:Europe/Istanbul}") String zone,
            @Value("${site-ops.digest.enabled:true}") boolean enabled,
            @Value("${site-ops.digest.time:08:30}") String time,
            @Value("${site-ops.digest.window:PT3H}") Duration window,
            @Value("${site-ops.digest.days:MONDAY,TUESDAY,WEDNESDAY,THURSDAY,FRIDAY,SATURDAY}") Set<DayOfWeek> days) {
        this.properties = properties;
        this.tasks = tasks;
        this.people = people;
        this.conversation = conversation;
        this.outbound = outbound;
        this.clock = clock;
        this.zone = ZoneId.of(zone);
        this.enabled = enabled;
        this.from = LocalTime.parse(time);
        this.window = window;
        this.days = Set.copyOf(days);
    }

    /** @return how many people were looked at */
    @Transactional
    public int runOnce() {
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(zone));
        if (!enabled || !days.contains(now.getDayOfWeek())) {
            return 0;
        }
        ZonedDateTime start = now.toLocalDate().atTime(from).atZone(zone);
        if (now.isBefore(start) || !now.isBefore(start.plus(window))) {
            return 0;
        }
        UUID org = properties.orgId();
        int looked = 0;
        for (UUID personId : tasks.findPeopleWithOpenWork(org)) {
            Person person = people.find(org, personId).filter(Person::active).orElse(null);
            if (person == null) {
                continue;
            }
            looked++;
            // The key is the day and the person: a second call this morning queues nothing.
            outbound.enqueue(org, person.id(), InboundProcessor.directChat(person),
                    "Günaydın. Bugün sizi bekleyenler:\n\n" + conversation.summary(person),
                    null, "digest:" + now.toLocalDate() + ":" + person.id(), null);
        }
        return looked;
    }
}
