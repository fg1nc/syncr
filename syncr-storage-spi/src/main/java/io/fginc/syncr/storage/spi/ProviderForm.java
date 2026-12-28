package io.fginc.syncr.storage.spi;

import java.net.URI;
import java.util.List;
import java.util.Objects;

/** Public, credential-free metadata shared by interactive clients. Never include a real credential as an example. */
public record ProviderForm(String label, String note, List<Field> fields) {
    public ProviderForm {
        fields = List.copyOf(fields);
        if (fields.stream().map(Field::key).distinct().count() != fields.size())
            throw new IllegalArgumentException("Duplicate storage parameter");
    }

    public enum Control {
        TEXT,
        PASSWORD,
        PATH,
        DIRECTORY,
        HTTPS_URL,
        NUMBER,
        CHECKBOX,
        SELECT
    }

    /** Secret controls go only to credentials. A visible value can also belong to the credentials file. */
    public record Field(
            String key,
            String label,
            Control control,
            boolean secret,
            boolean required,
            String hint,
            String pattern,
            int max,
            List<String> choices) {
        public Field {
            Objects.requireNonNull(control);
            if (!key.matches("[A-Za-z][A-Za-z0-9_.-]*")) throw new IllegalArgumentException("Invalid parameter key");
            choices = List.copyOf(choices);
            if (control == Control.PASSWORD && !secret)
                throw new IllegalArgumentException("Passwords must be credentials");
            if (control == Control.SELECT && choices.isEmpty()) throw new IllegalArgumentException("Missing choices");
            if (!pattern.isEmpty()) java.util.regex.Pattern.compile(pattern);
        }

        public Field(String key, String label, Control control, boolean required, String hint) {
            this(key, label, control, control == Control.PASSWORD, required, hint, "", Integer.MAX_VALUE, List.of());
        }

        public static Field number(String key, String label, int max, int fallback) {
            return new Field(key, label, Control.NUMBER, false, false, Integer.toString(fallback), "", max, List.of());
        }

        public static Field choice(String key, String label, String... choices) {
            return new Field(key, label, Control.SELECT, false, false, choices[0], "", 0, List.of(choices));
        }

        public Field matching(String regex) {
            return new Field(key, label, control, secret, required, hint, regex, max, choices);
        }

        /** Empty optional answers defer to provider defaults. Never echo the supplied value on failure. */
        public String parse(String raw) {
            String value = raw == null ? "" : control == Control.PASSWORD ? raw : raw.strip();
            if (value.isEmpty()) {
                if (required) throw new IllegalArgumentException(label + " is required");
                return "";
            }
            boolean valid;
            try {
                valid = !value.chars().anyMatch(Character::isISOControl)
                        && (pattern.isEmpty() || value.matches(pattern))
                        && switch (control) {
                            case NUMBER ->
                                value.matches("[0-9]+")
                                        && Integer.parseInt(value) >= 1
                                        && Integer.parseInt(value) <= max;
                            case SELECT -> choices.contains(value);
                            case CHECKBOX -> value.equals("true") || value.equals("false");
                            case HTTPS_URL -> {
                                URI uri = URI.create(value);
                                yield "https".equals(uri.getScheme())
                                        && uri.getHost() != null
                                        && uri.getUserInfo() == null
                                        && uri.getQuery() == null
                                        && uri.getFragment() == null
                                        && uri.getPort() != 0
                                        && uri.getPort() <= 65535;
                            }
                            case DIRECTORY, PATH -> {
                                java.nio.file.Path.of(value);
                                yield true;
                            }
                            default -> true;
                        };
            } catch (IllegalArgumentException invalid) {
                valid = false;
            }
            if (!valid) throw new IllegalArgumentException("Invalid " + label + " (" + format() + ")");
            if (control == Control.PATH || control == Control.DIRECTORY) {
                if (value.startsWith("~/"))
                    value = java.nio.file.Path.of(System.getProperty("user.home"))
                            .resolve(value.substring(2))
                            .toString();
                return java.nio.file.Path.of(value).toAbsolutePath().normalize().toString();
            }
            return value;
        }

        public String format() {
            return switch (control) {
                case NUMBER -> "1–" + max + ", default " + hint;
                case SELECT -> String.join("/", choices) + ", default " + choices.getFirst();
                case CHECKBOX -> "yes/no, default no";
                case HTTPS_URL -> "HTTPS URL without credentials, query or fragment";
                default -> hint;
            };
        }
    }
}
