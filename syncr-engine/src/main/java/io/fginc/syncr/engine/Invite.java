package io.fginc.syncr.engine;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * A single string that tells a second device where a repository lives, so it can join it without
 * anyone reading six values aloud. It is short enough to put in a QR code.
 *
 * <p>What it carries is deliberately narrow: the backend, the fields that locate the repository on
 * that backend, the repository id, and optionally the passphrase. What it never carries is how this
 * device authenticates to the backend. An SSH key, a known-hosts file and a trust store are paths on
 * this machine and mean nothing on another one; provider credentials are this operator's, not the
 * repository's. The second device authenticates to the backend itself.
 *
 * <p>An invite that includes the passphrase is the repository. There is no expiry and no revocation,
 * because nothing in the format could enforce either against someone who already holds the string.
 * Treat it exactly as you would treat the passphrase, and prefer {@link #withoutPassphrase()} plus a
 * separate channel when the code will be on a screen someone else can photograph.
 */
public record Invite(String providerId, Map<String, String> location, String repoId, Optional<String> passphrase) {

    /** Versioned so a future format can be refused by name rather than misread. */
    public static final String PREFIX = "syncr1:";

    /**
     * Fields that locate a repository, per provider. This is an allowlist rather than a denylist:
     * a new provider config key is excluded until someone decides it belongs in an invite, which is
     * the safe direction for a value that may hold a credential or a local path. A Dropbox app key is
     * public, and an app limited to its own folder is the only one that sees the repository in it.
     */
    private static final Map<String, Set<String>> LOCATION_KEYS = Map.of(
            "filesystem", Set.of("root"),
            "sftp", Set.of("host", "port", "user", "root"),
            "webdav", Set.of("url", "user"),
            "ftp", Set.of("host", "port", "user", "root", "protocol"),
            "s3", Set.of("root"),
            "gdrive", Set.of("root"),
            "dropbox", Set.of("root", "appKey"));

    public Invite {
        if (providerId == null || providerId.isBlank()) throw new IllegalArgumentException("provider is required");
        if (repoId == null || !repoId.matches("[a-z2-7]{26}")) {
            // The same form `syncr connect --repository` accepts, so an invite never
            // needs a conversion step a person could get wrong.
            throw new IllegalArgumentException("repository id must be 26 characters of a-z2-7");
        }
        Set<String> allowed = LOCATION_KEYS.get(providerId);
        if (allowed == null) throw new IllegalArgumentException("unsupported provider: " + providerId);
        for (String key : location.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException(providerId + " invites cannot carry " + key);
            }
        }
        location = Map.copyOf(new TreeMap<>(location));
        passphrase = passphrase == null ? Optional.empty() : passphrase;
    }

    /** Builds an invite from a configured root, keeping only the fields that locate the repository. */
    public static Invite of(Config config, Optional<String> passphrase) {
        Set<String> allowed = LOCATION_KEYS.get(config.providerId());
        if (allowed == null) {
            throw new IllegalArgumentException("cannot share a " + config.providerId() + " repository");
        }
        String repoId = config.repoId().toString();
        Map<String, String> location = new TreeMap<>();
        config.providerConfig().forEach((key, value) -> {
            if (!allowed.contains(key) || value == null || value.isBlank()) return;
            // A root records where its own repository lives, so it already ends with the
            // repository id. `connect` appends that id itself, so carrying the stored value
            // would send the second device one level too deep.
            location.put(
                    key,
                    ROOT_KEYS.contains(key)
                            ? withoutRepositorySuffix(
                                    value, repoId, config.providerId().equals("filesystem"))
                            : value);
        });
        return new Invite(config.providerId(), location, repoId, passphrase);
    }

    /** Location keys that name the directory holding one repository. */
    private static final Set<String> ROOT_KEYS = Set.of("root", "url");

    private static String withoutRepositorySuffix(String value, String repoId, boolean filesystem) {
        // A recovery kit can come from another OS. Only filesystem roots use Windows separators.
        boolean trailing = value.endsWith("/") || (filesystem && value.endsWith("\\"));
        String trimmed = trailing ? value.substring(0, value.length() - 1) : value;
        if (!trimmed.endsWith("/" + repoId) && !(filesystem && trimmed.endsWith("\\" + repoId))) return value;
        int separator = trimmed.length() - repoId.length() - 1;
        // Keep the separator on a drive root: C: alone is relative to that drive's working directory.
        if (separator == 0 || (filesystem && separator == 2 && trimmed.charAt(1) == ':')) {
            return trimmed.substring(0, separator + 1);
        }
        return trimmed.substring(0, separator);
    }

    public Invite withoutPassphrase() {
        return new Invite(providerId, location, repoId, Optional.empty());
    }

    public boolean carriesPassphrase() {
        return passphrase.isPresent();
    }

    /** The shareable string: a version prefix and one unpadded base64url token, safe in a QR. */
    public String encode() {
        java.util.Map<String, String> fields = new LinkedHashMap<>();
        fields.put("p", providerId);
        fields.put("r", repoId);
        location.forEach((key, value) -> fields.put("l." + key, value));
        passphrase.ifPresent(value -> fields.put("s", value));
        return InviteCodec.encode(PREFIX, fields);
    }

    public static Invite decode(String text) {
        Map<String, String> fields = new LinkedHashMap<>(InviteCodec.decode(PREFIX, text));
        String provider = fields.remove("p");
        String repo = fields.remove("r");
        Optional<String> passphrase = Optional.ofNullable(fields.remove("s"));
        if (provider == null || repo == null) throw new IllegalArgumentException("invite is missing its repository");
        Map<String, String> location = new TreeMap<>();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (!entry.getKey().startsWith("l.")) {
                throw new IllegalArgumentException("invite carries an unknown field: " + entry.getKey());
            }
            location.put(entry.getKey().substring(2), entry.getValue());
        }
        return new Invite(provider, location, repo, passphrase);
    }

    /** Never includes the passphrase, so an invite can be logged or shown while being described. */
    @Override
    public String toString() {
        return "Invite[" + providerId + " " + repoId + " " + location + (carriesPassphrase() ? " +passphrase]" : "]");
    }
}
