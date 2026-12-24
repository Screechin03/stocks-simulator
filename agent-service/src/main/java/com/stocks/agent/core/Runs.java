package com.stocks.agent.core;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Runs kept in memory: they are short (minutes) and their value is watching them happen. A restart forgets them,
 * which is said on the screen. Bounded, so a busy day can't fill the heap.
 */
@Component
public class Runs {

    private static final int KEEP = 300;

    private final Clock clock;
    private final Map<String, Run> runs = new LinkedHashMap<>();

    /*
     * A daily budget, for an exchange open to the internet: every run spends model calls on ONE key, and anyone can
     * make accounts. The gateway already slows each user to about a run a minute; this caps the day for everyone
     * together (perDay) and for each user (perUserPerDay). 0 = no cap, the default on your own machine.
     */
    private final int perDay;
    private final int perUserPerDay;
    private LocalDate day;
    private int startedToday;
    private final Map<String, Integer> startedBy = new HashMap<>();

    public Runs(Clock clock) {
        this(clock, 0, 0);
    }

    @Autowired
    public Runs(Clock clock, @Value("${agents.limits.per-day:0}") int perDay, @Value("${agents.limits.per-user-per-day:0}") int perUserPerDay) {
        this.clock = clock;
        this.perDay = perDay;
        this.perUserPerDay = perUserPerDay;
    }

    /** The day's budget is spent: 429, with when it comes back. */
    public static class Over extends RuntimeException {
        public Over(String message) {
            super(message);
        }
    }

    private void spend(String owner) {
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        if (!today.equals(day)) {
            day = today;
            startedToday = 0;
            startedBy.clear();
        }
        if (perDay > 0 && startedToday >= perDay) {
            throw new Over("The agents have used today's budget for everyone. They start again at midnight UTC.");
        }
        if (perUserPerDay > 0 && startedBy.getOrDefault(owner, 0) >= perUserPerDay) {
            throw new Over("You have used today's " + perUserPerDay + " agent runs. They start again at midnight UTC.");
        }
        startedToday++;
        startedBy.merge(owner, 1, Integer::sum);
    }

    /** One unfinished run of each kind per user: agents cost money, and two at once only confuse. */
    public synchronized Run start(String owner, Run.Kind kind) {
        boolean busy = runs.values().stream().anyMatch(r -> r.owner().equals(owner) && r.kind() == kind && !r.over());
        if (busy) throw new Busy("You already have an agent of this kind at work. Wait for it, or cancel it.");
        spend(owner); // after the busy check: a refused second run shouldn't cost a place in the budget
        if (runs.size() >= KEEP) {
            runs.values().stream().filter(Run::over).min(Comparator.comparing(Run::created))
                    .ifPresent(oldest -> runs.remove(oldest.id()));
        }
        Run run = new Run(UUID.randomUUID().toString(), owner, kind, clock.instant());
        runs.put(run.id(), run);
        return run;
    }

    /** Only the owner sees a run: someone else's id is as good as a missing one. */
    public synchronized Optional<Run> find(String id, String owner) {
        return Optional.ofNullable(runs.get(id)).filter(r -> r.owner().equals(owner));
    }

    public synchronized List<Run> of(String owner) {
        return runs.values().stream().filter(r -> r.owner().equals(owner))
                .sorted(Comparator.comparing(Run::created).reversed()).limit(20).toList();
    }

    public static class Busy extends RuntimeException {
        public Busy(String message) {
            super(message);
        }
    }
}
