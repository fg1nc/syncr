package io.fginc.syncr.storage.spi;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Provider credentials handed to a factory. They are separate from repository
 * encryption secrets (SECURITY.md), and this type never renders its values,
 * so an accidental log statement cannot leak them.
 */
public final class Credentials {

    private static final Credentials NONE = new Credentials(Map.of());

    private final Map<String, String> secrets;

    private Credentials(Map<String, String> secrets) {
        this.secrets = Map.copyOf(secrets);
    }

    public static Credentials none() {
        return NONE;
    }

    public static Credentials of(Map<String, String> secrets) {
        return new Credentials(Objects.requireNonNull(secrets, "secrets"));
    }

    public Optional<String> get(String key) {
        return Optional.ofNullable(secrets.get(key));
    }

    public boolean isEmpty() {
        return secrets.isEmpty();
    }

    @Override
    public String toString() {
        return "Credentials[" + secrets.size() + " redacted]";
    }
}
