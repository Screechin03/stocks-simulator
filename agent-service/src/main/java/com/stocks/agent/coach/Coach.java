package com.stocks.agent.coach;

import com.stocks.agent.coach.Activity.Trip;
import com.stocks.agent.core.AgentLoop;
import com.stocks.agent.core.Brain;
import com.stocks.agent.core.Problems;
import com.stocks.agent.core.Run;
import com.stocks.agent.core.Run.Stage;
import com.stocks.agent.core.Runs;
import com.stocks.agent.exchange.Exchange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallLimitBehavior;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The learner's skills: a profile kept in Cassandra, checked against what they really did on the exchange, and
 * grown by an agent that reads how they trade and writes the next skills for them.
 *
 * Who decides what: the model chooses what to practise and writes the steps; code checks every proposal, chooses
 * nothing, and is the only one that ever marks a skill done.
 */
@Component
public class Coach {

    private static final Logger log = LoggerFactory.getLogger(Coach.class);
    static final int MAX_OPEN = 6; // suggested skills not done yet: more would only be a list nobody finishes
    static final String SUGGESTED = "ai-";

    /** The profile as the page shows it. */
    public record Profile(List<Skill> skills, int done, int total, boolean coachReady, int openSuggested, int maxOpen) {
    }

    /** What a coaching run leaves: the skills it added. */
    public record Suggested(List<Skill> added) {
    }

    private final Brain brain;
    private final Exchange exchange;
    private final SkillStore store;
    private final Runs runs;
    private final ExecutorService threads;
    private final Clock clock;

    public Coach(Brain brain, Exchange exchange, SkillStore store, Runs runs, ExecutorService threads, Clock clock) {
        this.brain = brain;
        this.exchange = exchange;
        this.store = store;
        this.runs = runs;
        this.threads = threads;
        this.clock = clock;
    }

    /** The profile, checked now. A skill seen done for the first time is stored as done, and stays done. */
    public Profile profile(String user, String token) {
        return profile(user, Activity.of(exchange, token));
    }

    Profile profile(String user, Activity activity) {
        Map<String, SkillStore.Row> rows = store.of(user).stream().collect(Collectors.toMap(SkillStore.Row::id, r -> r));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS); // what Cassandra keeps
        List<Skill> skills = new ArrayList<>();
        // Suggested first, newest first: they are what the learner is working on.
        rows.values().stream().filter(r -> r.id().startsWith(SUGGESTED)).sorted(Comparator.comparing(SkillStore.Row::createdAt).reversed())
                .forEach(r -> skills.add(checked(user, r, true, r.name(), r.teaches(), r.reason(), r.steps(), r.goal(), r.createdAt(), activity, now)));
        for (Basics.Basic b : Basics.ALL) {
            SkillStore.Row r = rows.getOrDefault(b.id(), new SkillStore.Row(b.id(), null, null, null, null, null, null, null, 0));
            skills.add(checked(user, r, false, b.name(), b.teaches(), null, b.steps(), b.goal(), Instant.EPOCH, activity, now));
        }
        int done = (int) skills.stream().filter(s -> s.doneAt() != null).count();
        int open = (int) skills.stream().filter(s -> s.suggested() && s.doneAt() == null).count();
        return new Profile(skills, done, skills.size(), brain.ready(), open, MAX_OPEN);
    }

    private Skill checked(String user, SkillStore.Row row, boolean suggested, String name, String teaches, String reason, List<Skill.Step> steps,
                          Goal goal, Instant since, Activity activity, Instant now) {
        if (row.doneAt() != null) {
            return new Skill(row.id(), suggested, name, teaches, reason, steps, goal, row.createdAt(), row.doneAt(), goal.count(), goal.count(), "Done");
        }
        Goal.Progress p = goal.progress(activity, since);
        // Counts only grow: an order that fell out of the exchange's recent list still counted when it was seen.
        int have = goal.kind().monotonic() ? Math.max(p.have(), row.have()) : p.have();
        Instant doneAt = p.done() || have >= goal.count() && goal.kind().monotonic() ? now : null;
        if (have != row.have() || doneAt != null) {
            store.save(user, row.progress(have, doneAt)); // for a basic, the row holds only its progress
        }
        String text = doneAt != null ? "Done" : have == p.have() ? p.text() : have + " of " + goal.count();
        return new Skill(row.id(), suggested, name, teaches, reason, steps, goal, row.createdAt(), doneAt, have, goal.count(), text);
    }

    /** Starts the coach. It answers at once with the run; the skills arrive when it is done. */
    public Run suggest(String user, String token) {
        ChatModel model = brain.get();
        Activity activity = Activity.of(exchange, token);
        Profile profile = profile(user, activity);
        if (profile.openSuggested() >= MAX_OPEN) {
            throw new IllegalStateException("you have " + MAX_OPEN + " suggested skills to finish. Finish or drop one, then ask for more");
        }
        Set<String> symbols = exchange.instruments(token).stream().map(Exchange.Instrument::symbol).collect(Collectors.toSet());
        Run run = runs.start(user, Run.Kind.COACH);
        run.log("note", "Reading your profile and how you trade.", null);
        threads.submit(() -> {
            try {
                Coaching coaching = new Coaching(describe(profile), habits(activity, clock.instant()), symbols, profile.skills(), run, keep(user));
                var manager = DefaultToolCallingManager.builder().maxTotalToolCalls(Coaching.MAX_PROPOSALS + 4)
                        .onLimitExceeded(ToolCallLimitBehavior.RETURN_ERROR_RESPONSE).build();
                AgentLoop.Outcome outcome = new AgentLoop(model, manager, Coaching.MAX_PROPOSALS + 4).run(system(symbols),
                        "Suggest the next 3 skills for this learner.", List.of(ToolCallbacks.from(coaching)), coaching::done, run::cancelled,
                        AgentLoop.logTo(run, "coach"));
                run.addTokens(outcome.tokens());
                if (run.cancelled()) {
                    run.move(Set.of(Stage.THINKING), Stage.CANCELLED);
                    return;
                }
                if (coaching.kept() == null) {
                    run.fail("The coach could not write skills that pass the checks. Try again.");
                    return;
                }
                run.result(new Suggested(coaching.kept()));
                run.move(Set.of(Stage.THINKING), Stage.DONE);
                run.log("note", coaching.kept().size() + " new skills are in your profile.", null);
            } catch (RuntimeException e) {
                log.warn("coach run {} failed", run.id(), e);
                run.fail(Problems.say(e));
            }
        });
        return run;
    }

    private Function<List<Coaching.Draft>, List<Skill>> keep(String user) {
        return drafts -> drafts.stream().map(d -> {
            Instant now = clock.instant();
            Goal g = d.goal();
            SkillStore.Row row = new SkillStore.Row(SUGGESTED + UUID.randomUUID().toString().substring(0, 8), d.name().strip(), d.teaches().strip(),
                    d.reason().strip(), d.steps().stream().map(s -> new Skill.Step(s.text().strip(), s.page())).toList(),
                    new Goal(g.kind(), g.count(), g.symbol(), g.percent()), now, null, 0);
            store.save(user, row);
            return new Skill(row.id(), true, row.name(), row.teaches(), row.reason(), row.steps(), row.goal(), now, null, 0, g.count(),
                    "0 of " + g.count());
        }).toList();
    }

    /** Basics stay: they are the floor every learner shares. */
    public void drop(String user, String id) {
        if (!id.startsWith(SUGGESTED)) throw new IllegalArgumentException("only suggested skills can be dropped");
        store.delete(user, id);
    }

    static String describe(Profile p) {
        return p.skills().stream().map(s -> String.format(Locale.ROOT, "- %s [%s] %s. Goal: %s %d%s%s. %s",
                        s.name(), s.suggested() ? "suggested" : "basic", s.doneAt() != null ? "DONE" : "not done, " + s.progress(),
                        s.goal().kind(), s.goal().count(), s.goal().symbol() == null ? "" : " in " + s.goal().symbol(),
                        s.goal().percent() == null ? "" : " under " + s.goal().percent() + "%", s.teaches()))
                .collect(Collectors.joining("\n"));
    }

    /** The learner's way of trading in numbers, worked out by code: the model reads them, it does not count. */
    static String habits(Activity a, Instant now) {
        var o = a.orders();
        long market = o.stream().filter(x -> "MARKET".equals(x.type())).count();
        long limit = o.stream().filter(x -> "LIMIT".equals(x.type())).count();
        long filledLimit = o.stream().filter(x -> "LIMIT".equals(x.type()) && x.filledQuantity() > 0).count();
        long cancelled = o.stream().filter(x -> "CANCELLED".equals(x.status())).count();
        long rejected = o.stream().filter(x -> "REJECTED".equals(x.status())).count();
        long shorts = o.stream().filter(x -> "SHORT".equals(x.purpose())).count();
        var own = a.triggers().stream().filter(t -> !t.forced()).toList();
        List<Trip> trips = a.trips();
        long wins = trips.stream().filter(t -> t.pnlPaise() > 0).count();
        long won = trips.stream().mapToLong(Trip::pnlPaise).filter(x -> x > 0).sum();
        long lost = -trips.stream().mapToLong(Trip::pnlPaise).filter(x -> x < 0).sum();
        double worst = trips.stream().mapToDouble(Trip::gain).min().orElse(0);
        double hold = trips.stream().mapToLong(t -> Duration.between(t.openedAt(), t.closedAt()).toSeconds()).average().orElse(0);
        var bySymbol = a.trades().stream().collect(Collectors.groupingBy(Exchange.Trade::symbol, Collectors.counting()));
        StringBuilder s = new StringBuilder();
        s.append(String.format(Locale.ROOT, "Recent orders: %d (market %d, limit %d of which %d filled), cancelled %d, rejected %d, short sales %d.%n",
                o.size(), market, limit, filledLimit, cancelled, rejected, shorts));
        s.append(String.format(Locale.ROOT, "Stops and targets of their own: %d, of which fired %d.%n", own.size(),
                own.stream().filter(t -> "FIRED".equals(t.status()) || "DONE".equals(t.status())).count()));
        s.append(String.format(Locale.ROOT, "Trades by market: %s.%n", bySymbol.isEmpty() ? "none" : bySymbol));
        if (trips.isEmpty()) s.append("Round trips: none yet.\n");
        else s.append(String.format(Locale.ROOT, "Round trips: %d, won %d (%.0f%%), wins over losses %s, worst trip %.2f%%, average time in a trip %.0f minutes.%n",
                trips.size(), wins, 100.0 * wins / trips.size(), lost == 0 ? "no losses" : String.format(Locale.ROOT, "%.2f", won / (double) lost),
                worst * 100, hold / 60));
        s.append(String.format(Locale.ROOT, "Option deals: %d. Rules run live: %d.%n", a.deals().stream().filter(d -> "DONE".equals(d.status())).count(),
                a.strategies().size()));
        a.orders().stream().map(Exchange.Order::createdAt).filter(t -> t != null).max(Instant::compareTo)
                .ifPresent(t -> s.append("Last order: ").append(Duration.between(t, now).toMinutes()).append(" minutes ago.\n"));
        return s.toString();
    }

    private static String system(Set<String> symbols) {
        return """
                You coach a learner on Tilt, a practice stock exchange with play money and real Indian market prices.
                Pages: trade (order ticket, order book, stops and targets, short selling), options (calls and puts on NIFTY 50
                with their Greeks), strategies (test a trading rule on the past, then run it live), rewind (replay the order
                book around a past order), analytics (their numbers and report card), agents (AI researchers).
                Markets: %s.

                Your job: suggest the next 3 skills that would most improve how THIS learner trades.
                1. Call profile and habits first. Read what they have done, what they avoid, and where their numbers are weak
                   (big losses, no stops, only market orders, one market only, a low win rate, no shorts or options).
                2. Each skill must stretch them one step past what they do now. Do not repeat a skill they have, and do not
                   suggest what they already do well. Prefer skills about risk and discipline when their losses are large.
                3. Call propose with all 3 skills. Each has:
                   name: what to do, starting with a verb, sentence case, at most 60 characters. Example: "Buy back a short with a stop"
                   teaches: the idea behind it, in one or two plain sentences, at most 200 characters.
                   reason: why it is next for THIS learner, citing their own numbers, at most 200 characters.
                   steps: 2 to 5 concrete things to do on our pages, each with page set to where it happens (or null).
                   goal: exactly one of the kinds below. It counts only what they do after you suggest it, and code checks it.
                   Use symbol to tie it to one market when that matters, else leave it out.
                %s
                Write plainly. No dashes, no middle dots, no exclamation marks, no emojis. Amounts in rupees.
                If propose returns problems, fix every one and call propose again with all 3 skills.
                """.formatted(symbols.stream().sorted().collect(Collectors.joining(", ")), Goal.Kind.menu());
    }
}
