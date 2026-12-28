package io.fginc.syncr.cli;

import io.fginc.syncr.engine.PrivateFiles;
import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.ProviderForm.Control;
import io.fginc.syncr.storage.spi.ProviderForm.Field;
import io.fginc.syncr.storage.spi.Providers;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/** One interactive setup. The daemon receives a private file path, never credential values. */
final class ProviderPrompt {
    interface Terminal {
        String read(String prompt, boolean masked);

        void message(String text);
    }

    private final Map<String, String> entered = new LinkedHashMap<>();

    Backends.Target ask(
            String backend, String location, Path identity, Path knownHosts, Path file, boolean allowInsecure)
            throws IOException {
        if (location != null || identity != null || knownHosts != null)
            throw new IllegalArgumentException("--prompt replaces --location, --identity and --known-hosts");
        var console = System.console();
        if (console == null || !console.isTerminal())
            throw new IllegalArgumentException("--prompt needs an interactive terminal");
        String id = Backends.providerId(backend);
        ProviderForm form = Providers.discover()
                .factory(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown backend"))
                .form();
        var fixed = new HashMap<String, String>();
        if (id.equals("ftp")) {
            fixed.put("protocol", backend);
            fixed.put("allowInsecure", Boolean.toString(allowInsecure));
        }
        return collect(id, form, fixed, file == null ? null : Backends.credentials(file), new Terminal() {
            public String read(String prompt, boolean masked) {
                if (!masked) return console.readLine("%s", prompt);
                char[] answer = console.readPassword("%s", prompt);
                if (answer == null) return null;
                try {
                    return new String(answer);
                } finally {
                    Arrays.fill(answer, '\0');
                }
            }

            public void message(String text) {
                console.printf("%s%n", text);
            }
        });
    }

    Backends.Target collect(
            String id, ProviderForm form, Map<String, String> fixed, Credentials existing, Terminal terminal) {
        if (form.fields().isEmpty()) throw new IllegalArgumentException("Provider does not describe setup fields");
        terminal.message(form.label() + " — " + form.note());
        var config = new LinkedHashMap<String, String>();
        for (Field field : form.fields()) {
            String key = field.key();
            if (field.secret() && existing != null) {
                field.parse(existing.get(key).orElse(""));
                continue;
            }
            String value = fixed.get(key);
            if (value == null && existing != null && key.equals("appKey"))
                value = existing.get(key).orElse(null);
            if (value == null) value = askField(field, terminal);
            else value = field.parse(value);
            if (!value.isEmpty()) (field.secret() ? entered : config).put(key, value);
        }
        return new Backends.Target(id, Map.copyOf(config), existing == null ? Credentials.of(entered) : existing);
    }

    private static String askField(Field field, Terminal terminal) {
        String hint = field.format();
        String prompt = field.label() + (field.required() ? "" : " (optional)")
                + (hint.isEmpty() ? "" : " [" + hint + "]") + ": ";
        while (true) {
            String raw = terminal.read(prompt, field.control() == Control.PASSWORD);
            if (raw == null) throw new IllegalArgumentException("Storage setup cancelled");
            if (field.control() == Control.CHECKBOX)
                raw = switch (raw.strip().toLowerCase(Locale.ROOT)) {
                    case "y", "yes" -> "true";
                    case "n", "no" -> "false";
                    default -> raw;
                };
            try {
                return field.parse(raw);
            } catch (IllegalArgumentException invalid) {
                terminal.message(invalid.getMessage());
            }
        }
    }

    /** Called after placement and trust checks. Never replace a supplied credentials file. */
    Path save(Path existing) throws IOException {
        if (entered.isEmpty()) return existing;
        var file = Roots.configDirectory().resolve("secrets").resolve(UUID.randomUUID() + ".credentials");
        var properties = new Properties();
        properties.putAll(entered);
        var bytes = new ByteArrayOutputStream();
        properties.store(bytes, "Syncr provider credentials");
        PrivateFiles.write(file, bytes.toString(StandardCharsets.US_ASCII));
        entered.clear();
        return file;
    }
}
