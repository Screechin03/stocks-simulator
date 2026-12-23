package com.stocks.agent.coach;

import com.stocks.agent.core.Brain;
import com.stocks.agent.core.Run;
import com.stocks.agent.core.Runs;
import com.stocks.agent.core.Scripted;
import com.stocks.agent.exchange.Exchange;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static com.stocks.agent.coach.Fakes.activity;
import static com.stocks.agent.coach.Fakes.order;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CoachTest {

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC);
    private final Fakes.Store store = new Fakes.Store();

    private Coach coach(Brain brain, Exchange exchange) {
        return new Coach(brain, exchange, store, new Runs(clock), new Fakes.Inline(), clock);
    }

    private static Skill find(Coach.Profile p, String id) {
        return p.skills().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void aSkillOnceDoneStaysDoneWhenItsOrdersAreGone() {
        Coach coach = coach(mock(Brain.class), mock(Exchange.class));
        var cancelled = activity(List.of(order(1, "TCS", "BUY", "NORMAL", "LIMIT", 0, "CANCELLED")), List.of());

        Coach.Profile first = coach.profile("asha", cancelled);
        assertThat(find(first, "basic-cancel").doneAt()).isEqualTo(clock.instant());
        assertThat(find(first, "basic-limit").doneAt()).isNotNull();
        assertThat(first.done()).isEqualTo(2);
        assertThat(first.total()).isEqualTo(12);

        // Later the order is no longer in the exchange's newest 50: the profile remembers.
        Coach.Profile later = coach.profile("asha", activity(List.of(), List.of()));
        assertThat(find(later, "basic-cancel").progress()).isEqualTo("Done");
        assertThat(later.done()).isEqualTo(2);
        assertThat(coach.profile("ravi", activity(List.of(), List.of())).done()).isZero(); // each learner has their own
    }

    @Test
    void theCoachReadsTheLearnerAndOnlyCheckedSkillsAreKept() {
        Exchange exchange = mock(Exchange.class);
        when(exchange.orders(anyString())).thenReturn(List.of(order(1, "TCS", "BUY", "NORMAL", "MARKET", 10, "FILLED")));
        when(exchange.trades(anyString(), any(), anyInt())).thenReturn(new Exchange.TradePage(List.of(), null));
        when(exchange.triggers(anyString())).thenReturn(List.of());
        when(exchange.myOptions(anyString())).thenThrow(new IllegalStateException("options-service is down"));
        when(exchange.strategies(anyString())).thenReturn(List.of());
        when(exchange.instruments(org.mockito.ArgumentMatchers.anyString())).thenReturn(List.of(new Exchange.Instrument("TCS", "Tata Consultancy Services", null)));
        String bad = """
                {"proposal":{"skills":[{"name":"wait at your own price","teaches":"Limit orders.","reason":"You only use market orders.",
                 "steps":[{"text":"Open the ticket","page":"ticket"}],"goal":{"kind":"LIMIT_ORDER","count":50}}]}}""";
        String good = """
                {"proposal":{"skills":[
                 {"name":"Buy below the market three times","teaches":"A limit order waits in the book and earns the spread.",
                  "reason":"All of your recent orders were market orders.","steps":[{"text":"Look at the best bid on Trade.","page":"trade"},
                  {"text":"Place a buy one tick below it and wait.","page":"trade"}],"goal":{"kind":"LIMIT_FILLED","count":3,"symbol":"TCS"}},
                 {"name":"Set a stop on every buy","teaches":"A stop decides the loss before emotions do.","reason":"You have no stops yet.",
                  "steps":[{"text":"Buy a few shares.","page":"trade"},{"text":"Add a stop 1.5% below.","page":"trade"}],"goal":{"kind":"STOP","count":3}},
                 {"name":"Close five trips with small losses","teaches":"Small losses keep you in the game.","reason":"You have no finished trips yet.",
                  "steps":[{"text":"Sell when the stop says so.","page":"trade"},{"text":"Read your streak here.","page":"analytics"}],
                  "goal":{"kind":"SMALL_LOSSES","count":5,"percent":1.5}}]}}""";
        Scripted model = new Scripted()
                .calls("First, the learner.", "habits", "{}")
                .calls("Three skills.", "propose", bad)
                .calls("Fixed.", "propose", good);
        Brain brain = mock(Brain.class);
        when(brain.get()).thenReturn(model);
        when(brain.ready()).thenReturn(true);
        Coach coach = coach(brain, exchange);

        Run run = coach.suggest("asha", "token");

        assertThat(run.stage()).isEqualTo(Run.Stage.DONE);
        String habits = ((ToolResponseMessage) model.prompts.get(1).getInstructions().getLast()).getResponses().getFirst().responseData();
        assertThat(habits).contains("Recent orders: 1 (market 1, limit 0").contains("Round trips: none yet").contains("Option deals: 0");
        String refused = ((ToolResponseMessage) model.prompts.get(2).getInstructions().getLast()).getResponses().getFirst().responseData();
        assertThat(refused).contains("Not accepted").contains("capital letter").contains("wait at your own price").contains("is taken")
                .contains("give 2 to 5 steps").contains("must be 1 to 10, not 50");
        assertThat(((Coach.Suggested) run.result()).added()).hasSize(3);
        Coach.Profile p = coach.profile("asha", activity(List.of(), List.of()));
        assertThat(p.skills().subList(0, 3)).allMatch(Skill::suggested).allMatch(s -> s.doneAt() == null);
        assertThat(p.openSuggested()).isEqualTo(3);
        Skill stops = p.skills().stream().filter(s -> s.name().equals("Set a stop on every buy")).findFirst().orElseThrow();
        assertThat(stops.progress()).isEqualTo("0 of 3 stops set");
        assertThat(stops.steps()).extracting(Skill.Step::page).containsExactly("trade", "trade");

        coach.drop("asha", stops.id());
        assertThat(coach.profile("asha", activity(List.of(), List.of())).openSuggested()).isEqualTo(2);
        assertThatThrownBy(() -> coach.drop("asha", "basic-limit")).hasMessageContaining("only suggested");
    }

    @Test
    void suggestedSkillsCountOnlyWhatCameAfter() {
        Coach coach = coach(mock(Brain.class), mock(Exchange.class));
        store.save("asha", new SkillStore.Row("ai-1", "Cancel twice", "t", "r", List.of(new Skill.Step("Cancel.", "trade")),
                new Goal(Goal.Kind.CANCEL, 2, null, null), Fakes.at(5), null, 0));
        var orders = activity(List.of(order(1, "TCS", "BUY", "NORMAL", "LIMIT", 0, "CANCELLED"),   // before it was suggested
                order(6, "TCS", "BUY", "NORMAL", "LIMIT", 0, "CANCELLED")), List.of());

        Skill s = find(coach.profile("asha", orders), "ai-1");

        assertThat(s.have()).isEqualTo(1);
        assertThat(s.progress()).isEqualTo("1 of 2 cancelled orders");
    }
}
