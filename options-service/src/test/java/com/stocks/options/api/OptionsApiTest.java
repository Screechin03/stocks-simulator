package com.stocks.options.api;

import com.stocks.options.deals.Ledger;
import com.stocks.options.market.Contract;
import com.stocks.options.market.Dealer;
import com.stocks.options.market.Spot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.client.ResourceAccessException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.time.Clock;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The whole service with a real MySQL. Only the ledger, the price feed and the clock are stand-ins. */
@SpringBootTest(properties = {"options.sweep-every-ms=3600000", "options.settle-every-ms=3600000"})
@AutoConfigureMockMvc
@Testcontainers
class OptionsApiTest {

    @Container
    @ServiceConnection
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");

    /** Sunday 20 December 2026, 11:58 in India. The next hourly expiry is 13:00, the weekly one Tuesday 15:30. */
    static final Instant START = Instant.parse("2026-12-20T06:28:00Z");
    static final String HOURLY = "NIFTY50-2612201300-25700-C";
    static final String WEEKLY = "NIFTY50-2612221530-25700-C";

    @Autowired MockMvc mvc;
    @Autowired ApplicationContext context;
    @MockitoBean Ledger ledger;
    @MockitoBean Spot spot;
    @MockitoBean Clock clock;

    private final AtomicReference<Instant> now = new AtomicReference<>(START);
    private final AtomicLong price = new AtomicLong(2_565_045);
    private String trader;

    @BeforeEach
    void setUp() {
        trader = "asha-" + UUID.randomUUID();
        when(clock.instant()).thenAnswer(i -> now.get());
        when(spot.last("NIFTY50")).thenAnswer(i -> OptionalLong.of(price.get()));
    }

    private long ask(String contract) {
        return Dealer.quote(Contract.parse(contract), price.get(), now.get()).ask();
    }

    private long bid(String contract) {
        return Dealer.quote(Contract.parse(contract), price.get(), now.get()).bid();
    }

    private ResultActions deal(String request, String contract, String side, long quantity, long seen) throws Exception {
        return mvc.perform(post("/api/options/deals").contentType(MediaType.APPLICATION_JSON).with(jwt().jwt(j -> j.subject(trader)))
                .content("""
                        {"requestId":"%s","contract":"%s","side":"%s","quantity":%d,"seenPaise":%d}""".formatted(request, contract, side, quantity, seen)));
    }

    private ResultActions mine() throws Exception {
        return mvc.perform(get("/api/options/mine").with(jwt().jwt(j -> j.subject(trader))));
    }

    private void sweep() throws Exception {
        invoke("sweeper", "sweep");
    }

    private void settle() throws Exception {
        invoke("settler", "settle");
    }

    private void invoke(String bean, String method) throws Exception {
        Object target = context.getBean(bean);
        var m = target.getClass().getDeclaredMethod(method);
        m.setAccessible(true);
        m.invoke(target);
    }

    /** A nervous market and a higher rate both make a call dearer, on the board of whoever set them and nobody else's. */
    @Test
    void theEconomyChangesEveryPriceForTheOneWhoSetIt() throws Exception {
        long calm = Long.parseLong(mvc.perform(get("/api/options/board").with(jwt())).andReturn().getResponse().getContentAsString()
                .replaceAll("(?s).*?\"calls\":\\[\\[.*?\"mid\":(\\d+).*", "$1"));
        try {
            mvc.perform(put("/api/options/economy").with(jwt()).contentType(MediaType.APPLICATION_JSON).content("{\"rate\":0.12,\"fear\":2}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.fear").value(2.0));
            mvc.perform(get("/api/options/board").with(jwt()))
                    .andExpect(jsonPath("$.rate").value(0.12))
                    .andExpect(jsonPath("$.calls[0][0].mid").value(org.hamcrest.Matchers.greaterThan((int) calm)));
            mvc.perform(get("/api/options/board").with(jwt().jwt(j -> j.subject("someone-else"))))
                    .andExpect(jsonPath("$.rate").value(0.065));
            mvc.perform(put("/api/options/economy").with(jwt()).contentType(MediaType.APPLICATION_JSON).content("{\"rate\":0.5,\"fear\":1}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("The rate must be between 0% and 20%."));
        } finally {
            mvc.perform(put("/api/options/economy").with(jwt()).contentType(MediaType.APPLICATION_JSON).content("{\"rate\":0.065,\"fear\":1}"));
        }
    }

    @Test
    void theBoardPricesEverything() throws Exception {
        mvc.perform(get("/api/options/board").with(jwt()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spotPaise").value(2_565_045))
                .andExpect(jsonPath("$.synthetic").value(true))
                .andExpect(jsonPath("$.expiries", hasSize(5)))
                .andExpect(jsonPath("$.strikes", hasSize(21)))
                .andExpect(jsonPath("$.calls[0][10].contract").value(HOURLY))
                .andExpect(jsonPath("$.puts[1][10].greeks.delta").isNumber());
        mvc.perform(get("/api/options/board")).andExpect(status().isUnauthorized());
    }

    @Test
    void buyAndSellBackThroughTheLedger() throws Exception {
        long ask = ask(WEEKLY);
        deal("b1", WEEKLY, "BUY", 10, ask).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.pricePaise").value(ask));
        verify(ledger).exchange(startsWith("option-deal:"), eq(trader), eq("INR"), eq(10 * ask), eq(WEEKLY), eq(10L));

        long bid = bid(WEEKLY);
        deal("s1", WEEKLY, "SELL", 4, bid).andExpect(status().isOk());
        verify(ledger).exchange(startsWith("option-deal:"), eq(trader), eq(WEEKLY), eq(4L), eq("INR"), eq(4 * bid));
        mine().andExpect(jsonPath("$.positions", hasSize(1)))
                .andExpect(jsonPath("$.positions[0].quantity").value(6))
                .andExpect(jsonPath("$.positions[0].costPaise").value(6 * ask))
                .andExpect(jsonPath("$.positions[0].valuePaise").value(6 * bid))
                .andExpect(jsonPath("$.positions[0].state").value("OPEN"))
                .andExpect(jsonPath("$.deals", hasSize(2)));
    }

    @Test
    void pressingTwiceIsOneDeal() throws Exception {
        long ask = ask(WEEKLY);
        deal("twice", WEEKLY, "BUY", 3, ask).andExpect(status().isOk());
        deal("twice", WEEKLY, "BUY", 3, ask).andExpect(status().isOk());
        verify(ledger, times(1)).exchange(anyString(), anyString(), anyString(), anyLong(), anyString(), anyLong());
        mine().andExpect(jsonPath("$.positions[0].quantity").value(3));
    }

    @Test
    void aMovedPriceIsShownBeforeAnythingHappens() throws Exception {
        long seen = ask(WEEKLY);
        price.set(2_580_000); // the index jumped while you were looking
        deal("late", WEEKLY, "BUY", 5, seen)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.quote.ask").value(ask(WEEKLY)));
        verify(ledger, never()).exchange(anyString(), anyString(), anyString(), anyLong(), anyString(), anyLong());
        deal("late-2", WEEKLY, "BUY", 5, ask(WEEKLY)).andExpect(status().isOk());
    }

    @Test
    void aRefusalIsFinalAndSaysWhy() throws Exception {
        doThrow(new Ledger.Refused("not enough free cash")).when(ledger).exchange(anyString(), anyString(), eq("INR"), anyLong(), anyString(), anyLong());
        deal("poor", WEEKLY, "BUY", 9_999, ask(WEEKLY))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.detail").value("Not enough free cash"));
        deal("poor", WEEKLY, "BUY", 9_999, ask(WEEKLY)).andExpect(status().isUnprocessableContent());
        verify(ledger, times(1)).exchange(anyString(), anyString(), anyString(), anyLong(), anyString(), anyLong());
        mine().andExpect(jsonPath("$.positions", hasSize(0)));
    }

    /** The ledger got the request, but its answer was lost. The deal waits, then the sweeper asks again, same reference. */
    @Test
    void noAnswerIsFinishedLaterWithTheSameReference() throws Exception {
        doThrow(new ResourceAccessException("read timed out")).doNothing()
                .when(ledger).exchange(anyString(), anyString(), anyString(), anyLong(), anyString(), anyLong());
        deal("slow", WEEKLY, "BUY", 2, ask(WEEKLY)).andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("PENDING"));
        sweep();
        verify(ledger, times(1)).exchange(anyString(), anyString(), anyString(), anyLong(), anyString(), anyLong());
        now.set(START.plusSeconds(5));
        sweep();
        var references = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(ledger, times(2)).exchange(references.capture(), anyString(), anyString(), anyLong(), anyString(), anyLong());
        org.junit.jupiter.api.Assertions.assertEquals(references.getAllValues().get(0), references.getAllValues().get(1));
        mine().andExpect(jsonPath("$.positions[0].quantity").value(2));
    }

    @Test
    void atExpiryEveryHolderIsPaidOnceWithOneFixing() throws Exception {
        deal("hour", HOURLY, "BUY", 10, ask(HOURLY)).andExpect(status().isOk());
        now.set(Instant.parse("2026-12-20T07:29:30Z"));
        deal("too-late", HOURLY, "BUY", 1, ask(HOURLY)).andExpect(status().isBadRequest());

        now.set(Instant.parse("2026-12-20T07:30:02Z"));
        price.set(2_573_500); // 35 rupees above the strike
        when(ledger.redeem(HOURLY, 3_500)).thenReturn(1);
        settle();
        price.set(2_590_000); // a later price must not change anything
        settle();
        verify(ledger, times(1)).redeem(anyString(), anyLong());
        verify(ledger).redeem(HOURLY, 3_500);
        mine().andExpect(jsonPath("$.positions[0].state").value("PAID"))
                .andExpect(jsonPath("$.positions[0].valuePaise").value(35_000))
                .andExpect(jsonPath("$.positions[0].settlePaise").value(2_573_500));
    }

    /** A deal that lands in the ledger after the payout would never be paid: the payout waits for it. */
    @Test
    void thePayoutWaitsForDealsOnTheirWay() throws Exception {
        String contract = "NIFTY50-2612201300-25600-P";
        doThrow(new ResourceAccessException("ledger down")).when(ledger).exchange(anyString(), anyString(), anyString(), anyLong(), anyString(), anyLong());
        deal("held-up", contract, "BUY", 1, ask(contract)).andExpect(status().isAccepted());
        now.set(Instant.parse("2026-12-20T07:30:02Z"));
        settle();
        verify(ledger, never()).redeem(anyString(), anyLong());

        reset(ledger);
        doNothing().when(ledger).exchange(anyString(), anyString(), anyString(), anyLong(), anyString(), anyLong());
        sweep();
        settle();
        verify(ledger).redeem(eq(contract), anyLong());
    }

    @Test
    void explainsWhatIsWrong() throws Exception {
        deal("x1", "TCS", "BUY", 1, 100).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("Not an option: TCS."));
        deal("x2", "RELIANCE-2612221530-2500-C", "BUY", 1, 100).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("There are no options on RELIANCE."));
        deal("x3", WEEKLY, "BUY", 0, 100).andExpect(status().isBadRequest());
        when(spot.last(any())).thenReturn(OptionalLong.empty());
        deal("x4", WEEKLY, "BUY", 1, 100).andExpect(status().isServiceUnavailable());
    }

    @Test
    void scenariosRunFromNowToExpiry() throws Exception {
        mvc.perform(get("/api/options/scenarios").param("contract", WEEKLY).with(jwt()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.prices", hasSize(25)))
                .andExpect(jsonPath("$.times", hasSize(9)))
                .andExpect(jsonPath("$.values[8][24]").value(Math.round(2_565_045 * 1.08 / 5) * 5 - 2_570_000));
    }
}
