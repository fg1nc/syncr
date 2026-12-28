package io.fginc.syncr.testkit;

/** One scripted operation of a scenario. */
public record Step(int client, Kind kind, String path, String text) {

    public enum Kind {
        EDIT,
        DELETE,
        RESOLVE,
        PUBLISH,
        POLL,
        TICK
    }

    @Override
    public String toString() {
        return switch (kind) {
            case EDIT, RESOLVE -> "c" + client + " " + kind.name().toLowerCase() + " " + path + " \"" + text + "\"";
            case DELETE -> "c" + client + " delete " + path;
            case PUBLISH, POLL -> "c" + client + " " + kind.name().toLowerCase();
            case TICK -> "tick";
        };
    }

    public static Step parse(String line) {
        String[] f = line.trim().split(" ", 4);
        if (f[0].equals("tick")) {
            return new Step(0, Kind.TICK, null, null);
        }
        int client = Integer.parseInt(f[0].substring(1));
        Kind kind = Kind.valueOf(f[1].toUpperCase());
        String path = f.length > 2 ? f[2] : null;
        String text = f.length > 3 ? f[3].substring(1, f[3].length() - 1) : null;
        return new Step(client, kind, path, text);
    }
}
