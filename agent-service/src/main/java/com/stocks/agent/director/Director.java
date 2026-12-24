package com.stocks.agent.director;

import com.stocks.agent.core.AgentLoop;
import com.stocks.agent.core.Brain;
import com.stocks.agent.core.Critic;
import com.stocks.agent.core.Problems;
import com.stocks.agent.core.Run;
import com.stocks.agent.core.Run.Stage;
import com.stocks.agent.core.Runs;
import com.stocks.agent.exchange.Exchange;
import com.stocks.agent.exchange.Exchange.Dials;
import com.stocks.agent.exchange.Exchange.Economy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallLimitBehavior;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;

/**
 * The market director: a learner describes an event ("a surprise rate hike, then panic in IT"), the agent plans it
 * as timed changes to our own markets, a person approves, code carries it out while measuring, and the agent
 * explains what happened against what it expected.
 *
 * Plan, approve, act, observe, explain: the model decides WHAT, people decide WHETHER, code decides HOW.
 */
@Component
public class Director {

    private static final Logger log = LoggerFactory.getLogger(Director.class);
    private static final int SAMPLE_SECONDS = 5;
    private static final int AFTER_SECONDS = 30; // watch this long after the last step, then put everything back

    private final Brain brain;
    private final Exchange exchange;
    private final Runs runs;
    private final ExecutorService threads;
    private final Clock clock;
    /** One directed event per person at a time, or two plans would fight over the same markets. Each person's markets
     *  are their own (see Personal), so one person's event never waits for another's. owner: run id */
    private final Map<String, String> live = new ConcurrentHashMap<>();

    public Director(Brain brain, Exchange exchange, Runs runs, ExecutorService threads, Clock clock) {
        this.brain = brain;
        this.exchange = exchange;
        this.runs = runs;
        this.threads = threads;
        this.clock = clock;
    }

    public Run plan(String owner, String token, String brief) {
        if (brief == null || brief.isBlank() || brief.length() > 400) throw new IllegalArgumentException("describe the event in 1 to 400 characters");
        List<Exchange.Instrument> ours = ours(token);
        ChatModel model = brain.get();
        Run run = runs.start(owner, Run.Kind.DIRECTOR);
        run.result(new Directed(brief.strip(), null, null, Map.of(), List.of(), null, List.of()));
        run.log("note", "Planning: " + brief.strip(), null);
        threads.submit(() -> {
            try {
                // Two agents: the planner writes, the risk officer reviews from inside the planner's propose call.
                RiskOfficer officer = new RiskOfficer(new Critic(model, 10), exchange, token, ours, run);
                Planning planning = new Planning(exchange, token, ours, run, brief.strip(), officer);
                var manager = DefaultToolCallingManager.builder().maxTotalToolCalls(Planning.MAX_PROPOSALS + 10)
                        .onLimitExceeded(ToolCallLimitBehavior.RETURN_ERROR_RESPONSE).build();
                AgentLoop.Outcome outcome = new AgentLoop(model, manager, Planning.MAX_PROPOSALS + 6).run(SYSTEM, "The learner asks: " + brief.strip(),
                        List.of(ToolCallbacks.from(planning)), planning::done, run::cancelled, AgentLoop.logTo(run, "planner"));
                run.addTokens(outcome.tokens());
                if (run.cancelled()) {
                    run.move(Set.of(Stage.THINKING), Stage.CANCELLED);
                    return;
                }
                if (planning.broken() != null) throw planning.broken();
                if (planning.accepted() == null) {
                    run.fail("The agent could not make a plan that passes the checks. Try describing the event differently.");
                    return;
                }
                Directed d = (Directed) run.result();
                Directed ready = new Directed(d.brief(), planning.accepted(), null, Map.of(), List.of(), null, planning.reviews());
                run.result(ready);
                run.move(Set.of(Stage.THINKING), Stage.AWAITING_APPROVAL);
                run.log("note", ready.openConcerns().isEmpty() ? "The plan is ready. Nothing has changed yet: approve it to run it, or reject it."
                        : "The plan is ready, with the risk officer's open concerns. Nothing has changed yet: read them, then approve or reject.", null);
            } catch (RuntimeException e) {
                log.warn("director run {} failed while planning", run.id(), e);
                run.fail(Problems.say(e));
            }
        });
        return run;
    }

    /** A person said yes. The token is the one from THIS request: fresh, and the approver's own. */
    public void approve(Run run, String token) {
        if (live.putIfAbsent(run.owner(), run.id()) != null) throw new Runs.Busy("Another of your events is running your markets right now. Try again when it ends.");
        if (!run.move(Set.of(Stage.AWAITING_APPROVAL), Stage.RUNNING)) {
            live.remove(run.owner(), run.id());
            throw new IllegalStateException("only a plan that waits for approval can be approved");
        }
        threads.submit(() -> perform(run, token));
    }

    public void reject(Run run) {
        if (!run.move(Set.of(Stage.AWAITING_APPROVAL), Stage.REJECTED)) throw new IllegalStateException("only a plan that waits for approval can be rejected");
        run.log("note", "Rejected. Nothing was changed.", null);
    }

    private void perform(Run run, String token) {
        Directed d = (Directed) run.result();
        Plan plan = d.plan();
        List<Exchange.Instrument> ours = ours(token);
        Map<String, List<double[]>> prices = new ConcurrentHashMap<>();
        ours.forEach(i -> prices.put(i.symbol(), new CopyOnWriteArrayList<>()));
        long start = clock.millis();
        run.result(d.with(start, prices, List.of(), null));
        double[] doneAt = new double[plan.steps().size()];
        int next = 0;
        int end = plan.seconds() + AFTER_SECONDS;
        try {
            for (int second = 0; second <= end && !run.cancelled(); ) {
                double now = (clock.millis() - start) / 1000.0;
                if (now >= second) { // sample on a fixed grid, whatever the steps take
                    if (second % SAMPLE_SECONDS == 0) sample(ours, prices, now);
                    second++;
                }
                while (next < plan.steps().size() && plan.steps().get(next).second() <= now && !run.cancelled()) {
                    Plan.Step step = plan.steps().get(next);
                    apply(token, step);
                    doneAt[next] = (clock.millis() - start) / 1000.0;
                    run.log("step", step.says(), Map.of("step", next + 1, "second", Math.round(doneAt[next]), "action", step.action(),
                            "symbol", step.symbol() == null ? "" : step.symbol()));
                    next++;
                }
                Thread.sleep(200);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.warn("director run {} failed while running", run.id(), e);
            run.log("note", Problems.say(e), null);
        } finally {
            putBack(token, ours, run);
            live.remove(run.owner(), run.id());
        }
        sample(ours, prices, (clock.millis() - start) / 1000.0);
        List<Directed.Measured> measured = measure(plan, doneAt, next, prices);
        run.result(d.with(start, prices, measured, null));
        if (run.cancelled()) {
            run.move(Set.of(Stage.RUNNING), Stage.CANCELLED);
            return;
        }
        run.move(Set.of(Stage.RUNNING), Stage.DEBRIEFING);
        try {
            long[] tokens = {0};
            String debrief = AgentLoop.say(brain.get(), DEBRIEF, debriefTask(d.brief(), plan, measured, prices), tokens);
            run.addTokens(tokens[0]);
            run.result(d.with(start, prices, measured, debrief));
            run.move(Set.of(Stage.DEBRIEFING), Stage.DONE);
        } catch (RuntimeException e) {
            log.warn("director run {} failed to debrief", run.id(), e);
            run.fail(Problems.say(e));
        }
    }

    private void apply(String token, Plan.Step s) {
        switch (s.action()) {
            case DIALS -> exchange.setDials(token, s.symbol(), new Dials(or(s.volatility(), 1), or(s.trendPerMinute(), 0),
                    or(s.liquidity(), 1), or(s.spread(), 1), or(s.activity(), 1)));
            case SHOCK -> exchange.shock(token, s.symbol(), s.percent());
            case ECONOMY -> {
                Economy now = exchange.economy(token);
                exchange.setEconomy(token, new Economy(or(s.rate(), now.rate()), or(s.fear(), now.fear())));
            }
        }
    }

    /** Whatever happened, the shared markets go back to normal: the next learner must not find them in a crisis. */
    private void putBack(String token, List<Exchange.Instrument> ours, Run run) {
        try {
            for (Exchange.Instrument i : ours) exchange.setDials(token, i.symbol(), Dials.NORMAL);
            exchange.setEconomy(token, Economy.NORMAL);
            run.log("note", "Every market and the economy are back to normal.", null);
        } catch (RuntimeException e) {
            log.warn("could not put the markets back after run {}", run.id(), e);
            run.log("note", "Could not put every market back to normal. Use Reset in the Lab.", null);
        }
    }

    private void sample(List<Exchange.Instrument> ours, Map<String, List<double[]>> prices, double at) {
        for (Exchange.Instrument i : ours) {
            try {
                List<Exchange.Candle> c = exchange.candles(i.symbol(), 5, 1);
                if (!c.isEmpty()) prices.get(i.symbol()).add(new double[]{Math.round(at * 10) / 10.0, c.getLast().close() / 100.0});
            } catch (RuntimeException e) {
                // a missed sample is a gap in the line, not a reason to stop the event
            }
        }
    }

    /** For every step that ran, the markets it touched (all of ours for the economy): before and 30 s later. */
    static List<Directed.Measured> measure(Plan plan, double[] doneAt, int ran, Map<String, List<double[]>> prices) {
        List<Directed.Measured> out = new ArrayList<>();
        for (int k = 0; k < ran; k++) {
            Plan.Step s = plan.steps().get(k);
            List<String> symbols = s.action() == Plan.Action.ECONOMY ? prices.keySet().stream().sorted().toList() : List.of(s.symbol());
            for (String symbol : symbols) {
                List<double[]> line = prices.getOrDefault(symbol, List.of());
                Double before = at(line, doneAt[k] - 0.01, true);
                Double after = at(line, doneAt[k] + AFTER_SECONDS, false);
                if (before == null || after == null) continue;
                out.add(new Directed.Measured(k + 1, symbol, before, after, after / before - 1, s.says()));
            }
        }
        return out;
    }

    /** The last sample at or before `t` (before = true), or the last one up to `t` (after = false). */
    private static Double at(List<double[]> line, double t, boolean before) {
        Double found = null;
        for (double[] p : line) {
            if (p[0] <= t) found = p[1];
            else if (before) break;
        }
        return found;
    }

    private static String debriefTask(String brief, Plan plan, List<Directed.Measured> measured, Map<String, List<double[]>> prices) {
        String steps = plan.steps().stream().map(s -> String.format(Locale.ROOT, "at %ds %s %s: %s", s.second(), s.action(),
                s.symbol() == null ? "" : s.symbol(), s.says())).collect(Collectors.joining("\n"));
        String seen = measured.stream().map(m -> String.format(Locale.ROOT, "step %d, %s: %.2f to %.2f rupees (%+.2f%%) in the 30 s after",
                m.step(), m.symbol(), m.before(), m.after(), m.change() * 100)).collect(Collectors.joining("\n"));
        String whole = prices.entrySet().stream().filter(e -> e.getValue().size() > 1).sorted(Map.Entry.comparingByKey()).map(e -> {
            List<double[]> l = e.getValue();
            return String.format(Locale.ROOT, "%s: %.2f to %.2f (%+.2f%%) over the whole run", e.getKey(), l.getFirst()[1], l.getLast()[1],
                    (l.getLast()[1] / l.getFirst()[1] - 1) * 100);
        }).collect(Collectors.joining("\n"));
        return "The learner asked: " + brief + "\n\nThe plan, \"" + plan.title() + "\":\n" + steps + "\n\nWhat the plan expected: "
                + plan.expectation() + "\n\nWhat was measured:\n" + seen + "\n\n" + whole;
    }

    /** The learner's own copies of our shares: a plan moves their markets and nobody else's. */
    private List<Exchange.Instrument> ours(String token) {
        return exchange.instruments(token).stream().filter(Exchange.Instrument::ours).toList();
    }

    private static double or(Double v, double otherwise) {
        return v == null ? otherwise : v;
    }

    private static final String SYSTEM = """
            You are the market director of a teaching exchange. A learner describes an economic event; you turn it into
            a short, realistic plan of changes to OUR OWN shares and to the economy, so the learner can watch how
            markets respond. Nothing happens until the learner approves your plan, and everything returns to normal
            afterwards.

            Tools: markets() lists the shares you may steer with their sector, price and dials. economy() shows the
            interest rate and fear. propose(plan) submits the plan for checking. Call markets first, then propose.
            If propose returns problems, fix exactly those and propose again. A plan that passes the checks goes to
            a risk officer, who may send it back with concerns: fix each one, keep what was fine, propose again.

            Step actions:
            - DIALS for one symbol: volatility 0.2-5 (1 is normal: how far the fair price wanders), trendPerMinute
              -2 to 2 (percent drift per minute), liquidity 0.2-5 (shares shown at each price), spread 1-10 (how far
              apart buyers and sellers are), activity 0-5 (how often other traders arrive). Dials you leave out are
              set to normal.
            - SHOCK for one symbol: an instant news jump, percent between -20 and 20.
            - ECONOMY: rate as a fraction (0.065 = 6.5%), fear 0.5-3 (multiplies option volatility).

            At most 10 steps over at most 240 seconds; the first at second 0 to 10. Every step has `says`: one
            sentence for the learner, present tense, like a news ticker. Be realistic: sectors react differently
            (IT exporters earn in dollars, banks earn from rates, energy imports oil); shocks above 5% are for
            dramatic events only; fear and wide spreads come with bad news. In `expectation`, say in two sentences
            what you expect prices, spreads and options to do.
            """;

    private static final String DEBRIEF = """
            You are an economist explaining to a learner what just happened in a simulated market. Compare what the
            plan expected with what was measured. Be honest when the market did not do what was expected, and give
            the likely reason (random noise, the crowd, liquidity, a step too small to see). Plain words, at most 150
            words, no headings and no lists. Prices are in rupees.
            """;
}
