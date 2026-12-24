package com.stocks.agent.core;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class RunsTest {

    /** A clock we move by hand, to cross midnight. */
    static class Hands extends Clock {
        Instant now = Instant.parse("2026-12-24T10:00:00Z");
        public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }

    @Test
    void theDailyBudgetStopsEveryoneTogetherAndEachUserAloneThenComesBackAtMidnight() {
        Hands clock = new Hands();
        Runs runs = new Runs(clock, 3, 2);
        runs.start("alice", Run.Kind.RESEARCH).fail("test");
        runs.start("alice", Run.Kind.DIRECTOR).fail("test");
        assertThrows(Runs.Over.class, () -> runs.start("alice", Run.Kind.COACH), "alice used her 2");
        runs.start("bob", Run.Kind.RESEARCH).fail("test");
        assertThrows(Runs.Over.class, () -> runs.start("carol", Run.Kind.RESEARCH), "3 for everyone");
        clock.now = Instant.parse("2026-12-25T00:00:01Z");
        assertDoesNotThrow(() -> runs.start("carol", Run.Kind.RESEARCH));
    }

    @Test
    void noCapUnlessOneIsSet() {
        Runs runs = new Runs(Clock.systemUTC());
        for (int i = 0; i < 50; i++) runs.start("alice", Run.Kind.RESEARCH).fail("test");
    }
}
