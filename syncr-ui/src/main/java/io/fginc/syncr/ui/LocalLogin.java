package io.fginc.syncr.ui;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;

/** One instance per listening origin. Codes and sessions live only as long as that server. */
final class LocalLogin {
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final LinkedHashMap<String, Instant> codes = new LinkedHashMap<>();
    private final LinkedHashMap<String, Instant> sessions = new LinkedHashMap<>();

    LocalLogin(Clock clock) {
        this.clock = clock;
    }

    private String issue(LinkedHashMap<String, Instant> entries, long seconds) {
        Instant now = clock.instant();
        entries.values().removeIf(until -> !until.isAfter(now));
        if (entries.size() >= 128) entries.pollFirstEntry();
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        entries.put(secret, now.plusSeconds(seconds));
        return secret;
    }

    synchronized String code() {
        return issue(codes, 60);
    }

    synchronized String exchange(String code) {
        Instant until = codes.remove(code);
        return until != null && until.isAfter(clock.instant()) ? issue(sessions, 12 * 3600) : null;
    }

    synchronized boolean valid(String session) {
        Instant until = sessions.get(session);
        return until != null && until.isAfter(clock.instant());
    }

    synchronized void revoke(String session) {
        sessions.remove(session);
    }

    synchronized void clear() {
        codes.clear();
        sessions.clear();
    }
}
