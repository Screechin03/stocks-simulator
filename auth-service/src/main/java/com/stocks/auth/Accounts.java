package com.stocks.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

@Service
public class Accounts implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(Accounts.class);

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final List<String> bots;
    private final String botPassword;
    private final String decoyHash;

    public Accounts(JdbcClient jdbc, PasswordEncoder passwords, @Value("${auth.bots}") List<String> bots,
                    @Value("${auth.bot-password}") String botPassword) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.bots = bots;
        this.botPassword = botPassword == null || botPassword.isBlank() ? unknowable() : botPassword;
        if (botPassword == null || botPassword.isBlank()) {
            log.warn("BOT_PASSWORD is not set: the bots get a random password, so the simulator can't log in. ./dev.sh sets it.");
        }
        this.decoyHash = passwords.encode("no one has this password");
    }

    /** ApplicationRunner: runs once, after the context is ready and before the app reports itself as started. */
    @Override
    public void run(ApplicationArguments args) {
        for (String bot : bots) {
            jdbc.sql("""
                            INSERT INTO users (username, password_hash) VALUES (:name, :hash) AS fresh
                            ON DUPLICATE KEY UPDATE password_hash = fresh.password_hash""")
                    .param("name", bot).param("hash", passwords.encode(botPassword)).update();
        }
        log.info("bot accounts ready: {}", bots);
    }

    /** A password nobody knows. Better than a default anyone can read in the code: then nobody can log in as a bot. */
    private static String unknowable() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** @return false if the name is taken */
    public boolean register(String username, String password) {
        if (username.startsWith("bot-") || username.equals("system")) {
            return false; // reserved, and we don't say why
        }
        try {
            jdbc.sql("INSERT INTO users (username, password_hash) VALUES (:name, :hash)")
                    .param("name", username).param("hash", passwords.encode(password)).update();
            return true;
        } catch (DuplicateKeyException taken) {
            return false;
        }
    }

    public boolean passwordMatches(String username, String password) {
        Optional<String> hash = jdbc.sql("SELECT password_hash FROM users WHERE username = :name")
                .param("name", username).query(String.class).optional();
        // Unknown user: hash anyway. Otherwise the fast answer reveals which usernames exist (a timing attack).
        return passwords.matches(password, hash.orElse(decoyHash)) && hash.isPresent();
    }
}
