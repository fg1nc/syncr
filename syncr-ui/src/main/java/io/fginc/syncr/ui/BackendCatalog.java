package io.fginc.syncr.ui;

import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.ProviderForm.Field;
import io.fginc.syncr.storage.spi.Providers;
import java.util.Map;

/** Presentation and request binding for installed storage providers. */
final class BackendCatalog {
    private static final Providers INSTALLED = Providers.discover();

    static ProviderForm form(String id) {
        return INSTALLED
                .factory(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown backend"))
                .form();
    }

    private BackendCatalog() {}

    static String json() {
        return json(
                INSTALLED.ids(),
                INSTALLED.ids().stream()
                        .filter(id ->
                                INSTALLED.factory(id).orElseThrow() instanceof io.fginc.syncr.storage.spi.ServerTrust)
                        .collect(java.util.stream.Collectors.toSet()));
    }

    /**
     * @param pinning ids whose factory can be asked what server identity a first connection would
     *     have to trust, so the form knows an unknown host key is a question and not a dead end
     */
    static String json(java.util.Set<String> available, java.util.Set<String> pinning) {
        StringBuilder sb = new StringBuilder("{\"backends\":[");
        boolean first = true;
        for (String id : available.stream().sorted().toList()) {
            ProviderForm b = form(id);
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"id\":")
                    .append(WebUi.Json.quote(id))
                    .append(",\"label\":")
                    .append(WebUi.Json.quote(b.label()))
                    .append(",\"note\":")
                    .append(WebUi.Json.quote(b.note()))
                    .append(",\"trust\":")
                    .append(pinning.contains(id))
                    .append(",\"fields\":[");
            boolean firstField = true;
            for (Field f : b.fields()) {
                if (!firstField) {
                    sb.append(',');
                }
                firstField = false;
                sb.append("{\"key\":")
                        .append(WebUi.Json.quote(f.key()))
                        .append(",\"label\":")
                        .append(WebUi.Json.quote(f.label()))
                        .append(",\"secret\":")
                        .append(f.secret())
                        .append(",\"required\":")
                        .append(f.required())
                        .append(",\"control\":")
                        .append(WebUi.Json.quote(f.control().name().toLowerCase(java.util.Locale.ROOT)))
                        .append(",\"pattern\":")
                        .append(WebUi.Json.quote(f.pattern()))
                        .append(",\"max\":")
                        .append(f.max())
                        .append(",\"choices\":[")
                        .append(f.choices().stream()
                                .map(WebUi.Json::quote)
                                .collect(java.util.stream.Collectors.joining(",")))
                        .append("]")
                        .append(",\"hint\":")
                        .append(WebUi.Json.quote(f.hint()))
                        .append('}');
            }
            sb.append("]}");
        }
        return sb.append("]}").toString();
    }

    /** Configuration keys and secret keys, as the catalog tells them apart. */
    record Split(Map<String, String> config, Map<String, String> secrets) {}

    /** Splits submitted {@code f.<key>} values into configuration and secrets according to the catalog. */
    static Split split(String id, Map<String, String> form) {
        return bind(id, form, false, false);
    }

    static Split bind(String id, Map<String, String> form, boolean secretsOnly, boolean requireSecrets) {
        var fields = form(id).fields();
        Map<String, String> config = new java.util.LinkedHashMap<>();
        Map<String, String> secrets = new java.util.LinkedHashMap<>();
        for (String name : form.keySet()) {
            if (!name.startsWith("f.")) continue;
            String key = name.substring(2);
            if (fields.isEmpty()) {
                (secretsOnly ? secrets : config).put(key, form.get(name));
            } else if (fields.stream().noneMatch(f -> f.key().equals(key))) {
                throw new IllegalArgumentException("Unknown storage parameter");
            }
        }
        for (Field field : fields) {
            if (secretsOnly && !field.secret()) continue;
            String raw = form.get("f." + field.key());
            if (field.secret() && !requireSecrets && (raw == null || raw.isEmpty())) continue;
            String parsed = field.parse(raw);
            if (!parsed.isEmpty()) (field.secret() ? secrets : config).put(field.key(), parsed);
        }
        return new Split(config, secrets);
    }

    static Map<String, String> secrets(String id, Map<String, String> form) {
        return bind(id, form, true, false).secrets();
    }
}
