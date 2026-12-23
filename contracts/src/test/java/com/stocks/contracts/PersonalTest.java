package com.stocks.contracts;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PersonalTest {

    @Test
    void aCopyFitsTheSymbolColumnsAndIsTheSameEveryTime() {
        String copy = Personal.symbol("HDFCBANK", "a-twenty-char-name__");
        assertEquals(16, copy.length(), "the longest share plus the tag: VARCHAR(16)");
        assertEquals(copy, Personal.symbol("HDFCBANK", "a-twenty-char-name__"));
        assertTrue(Personal.wellFormed(copy));
        assertEquals("HDFCBANK", Personal.base(copy));
        assertEquals("NIFTY50", Personal.base("NIFTY50"));
    }

    @Test
    void onlyTheOwnerAndTheBotsMayTradeACopy() {
        String alices = Personal.symbol("TCS", "alice");
        assertTrue(Personal.mayTrade("alice", alices));
        assertFalse(Personal.mayTrade("bob", alices));
        assertTrue(Personal.mayTrade("bot-maker", alices));
        assertTrue(Personal.mayTrade("bob", "NIFTY50"), "shared markets are open to all");
        assertNotEquals(alices, Personal.symbol("TCS", "bob"));
        assertTrue(Personal.owns("ALICE", alices), "names are lowercase at login; the tag ignores case anyway");
    }
}
