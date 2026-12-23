package com.stocks.contracts;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Your own copy of a practice share. Every login trades its own TCS, RELIANCE, INFY and HDFCBANK, each with its own
 * order book, bots and dials, so a shock you set off moves your market and nobody else's. Real markets (NIFTY 50,
 * the S&P 500...) stay shared: their price comes from outside and no one can steer it.
 *
 * A copy's symbol is the share's plus a tag made from the username: TCS~K3F9A2X. Why compute the tag instead of
 * keeping a table of copies? Then every service can check who owns a market on its own, from the login in the token,
 * without asking another service or a database. Seven characters keep HDFCBANK~ inside the 16 our symbol columns hold.
 *
 * Interview note: this is multi-tenancy by namespacing. The engine, the ledger and the candles don't know about it at
 * all: to them TCS~K3F9A2X is just another symbol. Only the edges (who may trade it, what a browser is shown) do.
 */
public final class Personal {

    public static final char MARK = '~';
    private static final int LENGTH = 7;
    private static final Pattern WELL_FORMED = Pattern.compile("[A-Z0-9.]{1,8}~[A-Z0-9]{7}");

    private Personal() {
    }

    /** The same name always gives the same tag: SHA-256, written in base 36, first seven characters. */
    public static String tag(String username) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(username.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            String text = new BigInteger(1, hash).toString(36).toUpperCase(Locale.ROOT);
            return ("0".repeat(LENGTH) + text).substring(text.length()); // left-pad: a rare small number stays 7 long
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java has SHA-256", e);
        }
    }

    /** TCS for alice: TCS~K3F9A2X. */
    public static String symbol(String base, String username) {
        return base + MARK + tag(username);
    }

    /** TCS~K3F9A2X: TCS. A shared symbol is its own base. */
    public static String base(String symbol) {
        int at = symbol.indexOf(MARK);
        return at < 0 ? symbol : symbol.substring(0, at);
    }

    public static boolean isPersonal(String symbol) {
        return symbol.indexOf(MARK) >= 0;
    }

    /** Shaped like a copy: a base of up to 8 characters and a 7-character tag. Says nothing about whose it is. */
    public static boolean wellFormed(String symbol) {
        return WELL_FORMED.matcher(symbol).matches();
    }

    public static boolean owns(String username, String symbol) {
        return isPersonal(symbol) && symbol.equals(symbol(base(symbol), username));
    }

    /**
     * Shared markets are open to all. A copy only to its owner and to the bots, which are what make it a market:
     * the maker quotes in it and the crowd trades. Nobody can register a "bot-" name (see auth-service).
     */
    public static boolean mayTrade(String trader, String symbol) {
        return !isPersonal(symbol) || trader.startsWith("bot-") || owns(trader, symbol);
    }
}
