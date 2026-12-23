package com.stocks.agent.research;

import com.stocks.agent.core.AgentLoop;
import com.stocks.agent.core.Brain;
import com.stocks.agent.core.Critic;
import com.stocks.agent.core.Problems;
import com.stocks.agent.core.Run;
import com.stocks.agent.core.Run.Stage;
import com.stocks.agent.core.Runs;
import com.stocks.agent.exchange.Exchange;
import com.stocks.agent.exchange.Exchange.Backtest;
import com.stocks.agent.memory.Memory;
import com.stocks.agent.research.Finding.Curve;
import com.stocks.agent.research.Finding.Slice;
import com.stocks.agent.research.Finding.Trial;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallLimitBehavior;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * The strategy researcher: give it a market and a goal, it forms ideas, tests them, learns from each result and
 * chooses one rule; a skeptic reviews the choice; then plain code judges it on prices neither agent saw.
 */
@Component
public class Researcher {

    private static final Logger log = LoggerFactory.getLogger(Researcher.class);
    static final String DEFAULT_GOAL = "Beat buying and holding, with a fall of at most 10%.";

    public record Request(String symbol, String period, String goal, int tries) {
    }

    /** Which helpers a research has: the evaluation turns them off and on to measure what each one is worth. */
    public record Options(boolean skeptic, boolean memory) {
        public static final Options FULL = new Options(true, true);
    }

    /** A request that passed the checks. */
    public record Task(Exchange.Instrument market, String period, String goal, int tries) {
    }

    private final Brain model;
    private final Exchange exchange;
    private final Runs runs;
    private final ExecutorService threads;
    private final Memory memory;
    private final Clock clock;

    public Researcher(Brain model, Exchange exchange, Runs runs, ExecutorService threads, Memory memory, Clock clock) {
        this.model = model;
        this.exchange = exchange;
        this.runs = runs;
        this.threads = threads;
        this.memory = memory;
        this.clock = clock;
    }

    public Run start(String owner, String token, Request r) {
        Task task = check(r);
        ChatModel brain = model.get(); // fails here, before a run exists, if no model is set up
        Run run = runs.start(owner, Run.Kind.RESEARCH);
        run.log("note", "Researching " + task.market().symbol() + " over " + words(task.period()) + ". Goal: " + task.goal(), null);
        threads.submit(() -> {
            try {
                Finding f = research(run, brain, token, task, Options.FULL);
                if (f == null) {
                    run.move(Set.of(Stage.THINKING), Stage.CANCELLED);
                    return;
                }
                run.result(f);
                run.move(Set.of(Stage.THINKING), Stage.DONE);
                remember(run, f, task.market());
            } catch (NoRuleTested e) {
                run.fail(e.getMessage());
            } catch (RuntimeException e) {
                log.warn("research run {} failed", run.id(), e);
                run.fail(Problems.say(e));
            }
        });
        return run;
    }

    public Task check(Request r) {
        if (!Set.of("ONE_MONTH", "ONE_YEAR", "FIVE_YEARS").contains(r.period())) throw new IllegalArgumentException("period must be ONE_MONTH, ONE_YEAR or FIVE_YEARS");
        if (r.tries() < 3 || r.tries() > 12) throw new IllegalArgumentException("tries must be between 3 and 12");
        String goal = r.goal() == null || r.goal().isBlank() ? DEFAULT_GOAL : r.goal().strip();
        if (goal.length() > 300) throw new IllegalArgumentException("the goal must be at most 300 characters");
        // Research is about a company's real past. A learner's copy (TCS~K3F9A2X) has the same past as TCS itself.
        String symbol = r.symbol() == null ? "" : r.symbol().split("~")[0];
        Exchange.Instrument market = exchange.instruments().stream().filter(i -> i.symbol().equals(symbol)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("there is no market called " + symbol));
        return new Task(market, r.period(), goal, r.tries());
    }

    /**
     * One research from question to verdict. Used by research runs and, many times over, by evaluations.
     *
     * @return the finding, or null if the run was cancelled
     */
    public Finding research(Run run, ChatModel brain, String token, Task t, Options o) {
        boolean recall = o.memory() && memory.on();
        Skeptic skeptic = o.skeptic() ? new Skeptic(new Critic(brain, 12), run, t.goal(), recall ? memory : null) : null;
        Desk desk = new Desk(exchange, token, t.market().symbol(), t.period(), t.tries(), run, skeptic);
        if (skeptic != null) skeptic.reviews(desk);
        List<Object> tools = new ArrayList<>(List.of(desk));
        if (recall) tools.add(new Recall(memory, desk, run, "researcher", 2));
        // The framework's own limit is a second fence behind the desk's count: invalid calls cost no try, but a
        // model stuck in a loop of invalid calls is still stopped. Spring AI counts every tool call in the
        // conversation so far, so the fence covers the answers to objections and the lookups as well.
        int answers = skeptic == null ? 0 : Desk.MAX_OBJECTIONS * Desk.EXTRA_TRIES;
        var manager = DefaultToolCallingManager.builder()
                .maxTotalToolCalls((t.tries() + answers) * 3 + 4 + Desk.MAX_OBJECTIONS + 2)
                .onLimitExceeded(ToolCallLimitBehavior.RETURN_ERROR_RESPONSE)
                .build();
        AgentLoop loop = new AgentLoop(brain, manager, (t.tries() + answers) * 2 + 8 + Desk.MAX_OBJECTIONS);
        AgentLoop.Outcome outcome = loop.run(system(t.market(), t.period(), t.tries(), skeptic != null, recall), "The goal: " + t.goal(),
                List.of(ToolCallbacks.from(tools.toArray())), desk::submitted, run::cancelled, AgentLoop.logTo(run, "researcher"));
        run.addTokens(outcome.tokens());
        if (run.cancelled()) return null;
        if (desk.broken() != null) throw desk.broken();
        return judge(t.market().symbol(), t.period(), t.goal(), desk);
    }

    /** Into the memory, for the next researcher. A failure costs the memory one run, never the run itself. */
    private void remember(Run run, Finding f, Exchange.Instrument market) {
        if (!memory.on()) return;
        try {
            memory.remember(f, market.name(), clock.millis());
            run.log("note", "Saved to the research memory, for later runs.", null);
        } catch (RuntimeException e) {
            log.warn("could not remember research run {}", run.id(), e);
            run.log("note", "Could not save this run to the research memory: " + Problems.say(e), null);
        }
    }

    /** Code, not the model, decides whether the rule held up. */
    static Finding judge(String symbol, String period, String goal, Desk desk) {
        List<Trial> trials = desk.trials();
        if (trials.isEmpty()) throw new NoRuleTested();
        boolean agentChose = desk.chosen() != null;
        Trial chosen = agentChose ? desk.chosen()
                : trials.stream().max(Comparator.comparingDouble(t -> t.gain() - t.held())).orElseThrow();
        Backtest b = desk.result(chosen);
        Slice seen = Desk.seen(b);
        Slice unseen = Desk.unseen(b);
        boolean heldUp = unseen.gain() > unseen.held();
        List<Finding.Review> reviews = desk.reviews();
        String verdict = (heldUp
                ? String.format(Locale.ROOT, "Held up. In the 30%% it never saw, %s made %+.1f%% against %+.1f%% for buying and holding.", chosen.rule(), unseen.gain() * 100, unseen.held() * 100)
                : String.format(Locale.ROOT, "Did not hold up. In the 30%% it never saw, %s made %+.1f%% against %+.1f%% for buying and holding.", chosen.rule(), unseen.gain() * 100, unseen.held() * 100))
                + (trials.size() > 1 ? String.format(Locale.ROOT, " It tried %d rules and kept the best: the best of many always looks better than it is, by luck alone. Only the unseen part is a fair test.", trials.size()) : "")
                + (agentChose ? "" : " The agent ran out of turns before choosing, so its best rule in the research period was judged instead.")
                + (agentChose ? skeptic(reviews, chosen, heldUp) : "");
        return new Finding(symbol, period, goal, trials, chosen, agentChose ? desk.why() : "", agentChose, seen, unseen, heldUp, verdict, curve(b), reviews);
    }

    /** Was the second agent right? Only the hidden data can say, so the code says it. */
    static String skeptic(List<Finding.Review> reviews, Trial chosen, boolean heldUp) {
        if (reviews.isEmpty()) return "";
        Finding.Review last = reviews.getLast();
        String changed = reviews.getFirst().rule().equals(chosen.rule()) ? ""
                : " After the skeptic's objections the researcher changed its choice from " + reviews.getFirst().rule() + " to " + chosen.rule() + ".";
        String outcome;
        if (!last.answered()) outcome = " The skeptic gave no verdict.";
        else if (last.accepted()) outcome = heldUp ? " The skeptic accepted it, and the hidden data agreed."
                : " The skeptic accepted it too, and both were wrong: only unseen prices can tell.";
        else outcome = heldUp ? " The skeptic still objected, but the rule held up anyway."
                : " The skeptic still objected, and the hidden data proved it right.";
        return changed + outcome;
    }

    private static Curve curve(Backtest b) {
        long[] time = b.course().time();
        int n = time.length;
        int step = Math.max(1, (int) Math.ceil(n / 300.0));
        int size = (n + step - 1) / step;
        long[] t = new long[size], w = new long[size], h = new long[size];
        for (int i = 0, j = 0; i < n; i += step, j++) {
            t[j] = time[i];
            w[j] = b.course().worth()[i];
            h[j] = b.course().held()[i];
        }
        return new Curve(t, w, h, time[Desk.split(b)]);
    }

    private static String system(Exchange.Instrument market, String period, int tries, boolean skeptic, boolean recall) {
        return """
                You are a quantitative researcher teaching a learner by example. You look for one simple trading rule
                for %s%s, on %s. Costs are included in every test.

                The rules you can test, each a type and two numbers:
                - CROSSOVER first, second: own the shares while the average of the last `first` bars is above the
                  average of the last `second` bars (first < second). Follows trends.
                - DIP first, second: buy when the price is `second` percent below its `first`-bar average, sell when it
                  is back at the average. Bets on a return to normal.
                - BREAKOUT first, second: buy when the price beats the high of the last `first` bars, sell when it
                  falls below the low of the last `second` bars. Follows momentum.

                You only ever see the first 70%% of the history, the research period. The last 30%% is kept from you
                and will judge your final choice: a rule that only fits the research period will fail there. So
                prefer rules that make economic sense, trade often enough to mean something (at least 5 round trips),
                and are not fragile: if a neighbour of your best setting does much worse, distrust it.

                You have %d tries. Before each backtest, write one or two plain sentences about what you learned and
                what you will test next. Explore different types before fine-tuning one. When you are done, call
                submit with your best rule and why. Plain words, no jargon without explaining it.
                """.formatted(market.symbol(), market.name() == null ? "" : " (" + market.name() + ")", words(period), tries)
                + (recall ? """

                Before your first test you may look up earlier research with pastResearch (two lookups). Use it as a
                hint about what to test, never as proof: an old result is about other prices.
                """ : "")
                + (skeptic ? """

                A skeptical reviewer reads every submission and may send it back with objections. Answer them with
                evidence, using the extra tries you are given, then submit again. Keep your rule if the evidence still
                supports it: changing your mind is right only when the evidence says so.
                """ : "");
    }

    static String words(String period) {
        return switch (period) {
            case "ONE_MONTH" -> "5-minute bars over the last month";
            case "ONE_YEAR" -> "hourly bars over the last year";
            default -> "daily bars over the last 5 years";
        };
    }

    static class NoRuleTested extends RuntimeException {
        NoRuleTested() {
            super("The agent did not test a single rule, so there is nothing to judge. Try again, or try another market.");
        }
    }
}
