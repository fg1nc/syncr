package io.fginc.syncr.ui;

import static io.fginc.syncr.ui.WebUi.Json.quote;

import io.fginc.syncr.engine.Config;
import io.fginc.syncr.engine.Daemon;
import io.fginc.syncr.engine.EngineException;
import io.fginc.syncr.engine.FolderAction;
import io.fginc.syncr.engine.Invite;
import io.fginc.syncr.engine.PeerConfiguration;
import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.engine.peer.RelayConfiguration;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** Explicit local-only actions. The caller has already checked token, POST header and origin. */
final class LocalAdmin {
    private LocalAdmin() {}

    private static String value(Map<String, String> form, String key) {
        var field = form.get(key);
        if (field == null || field.isBlank() || field.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Invalid or missing " + key);
        return field;
    }

    private static String result(String report) {
        return "{\"report\":" + quote(report) + "}";
    }

    private static String control(Daemon daemon, String command) {
        var lines = daemon.handle(command);
        if (lines.getFirst().startsWith("ERROR"))
            throw new EngineException(lines.getFirst().substring(6));
        var report = new java.util.ArrayList<>(lines.subList(1, lines.size()));
        if (lines.getFirst().startsWith("OK ")) report.addFirst(lines.getFirst().substring(3));
        return result(report.isEmpty() ? "Done" : String.join("\n", report));
    }

    /** Offline structural check. Do not contact a kit-supplied host or echo parser errors. */
    private static Invite recoveryKit(String encoded) {
        try {
            if (encoded.length() > 54_000) throw new IllegalArgumentException();
            byte[] data = Base64.getDecoder().decode(encoded);
            if (data.length > 40_000) throw new IllegalArgumentException();
            var config = Config.readKit(data);
            if (config.retained()) throw new IllegalArgumentException();
            var invite = Invite.of(config, Optional.empty());
            var backend = BackendCatalog.form(invite.providerId());
            for (var field : backend.fields()) {
                if (field.required() && !field.secret()) value(invite.location(), field.key());
            }
            return invite;
        } catch (IOException | RuntimeException invalid) {
            throw new IllegalArgumentException(
                    "Invalid or incomplete recovery kit. Export a fresh storage kit on a trusted device. For peer folders, use device enrollment.");
        }
    }

    private static String describeInvite(Map<String, String> form) throws IOException {
        var invite = form.containsKey("kit") ? recoveryKit(value(form, "kit")) : Invite.decode(value(form, "invite"));
        var fields = invite.location().entrySet().stream()
                .map(entry -> quote(entry.getKey()) + ":" + quote(entry.getValue()))
                .collect(Collectors.joining(","));
        return "{\"backend\":" + quote(invite.providerId()) + ",\"repository\":" + quote(invite.repoId())
                + ",\"fields\":{" + fields + "}}";
    }

    static String run(Daemon daemon, Map<String, String> form) throws IOException {
        String action = value(form, "action");
        if (action.equals("import")) return describeInvite(form);
        if (action.equals("listen")) return control(daemon, "peer-listen " + value(form, "address"));
        var entry = Roots.load(daemon.configDir())
                .find(Path.of(value(form, "root")))
                .orElseThrow(() -> new EngineException("Folder is not registered"));
        Path root = entry.root();
        if (action.equals("retry")) {
            daemon.addRoot(entry);
            return result("Watching " + root);
        }
        var config = Config.loadReadOnly(root);
        if (action.equals("identify"))
            return "{\"repository\":" + quote(config.repoId().encoded()) + "}";
        if (!config.repoId().encoded().equals(value(form, "repository")))
            throw new EngineException("Folder changed, refresh first");
        if (List.of("retire", "passphrase", "recreate", "switch").contains(action)) {
            char[] pass = value(form, "passphrase").toCharArray();
            try {
                String report =
                        daemon.changeRepository(root, config.repoId().encoded(), action, form.get("actor"), pass);
                if (daemon.session(root).isEmpty()) report += ". Folder could not reopen. Check its status.";
                return result(report);
            } finally {
                java.util.Arrays.fill(pass, '\0');
            }
        }
        var session = daemon.session(root).orElseThrow(() -> new EngineException("Folder is not open"));
        root = session.workspace().root();
        switch (action) {
            case "invite":
                return result(Invite.of(config, Optional.empty()).encode());
            case "kit": {
                if (config.retained()) throw new EngineException("Use peer enrollment to recover retained history");
                var buf = new ByteArrayOutputStream();
                config.writeKit(buf);
                String encoded = Base64.getEncoder().encodeToString(buf.toByteArray());
                recoveryKit(encoded);
                return "{\"kit\":" + quote(encoded) + "}";
            }
            case "relay": {
                var peer = PeerConfiguration.load(daemon.configDir()).find(root);
                if (peer == null) throw new EngineException("No configured peer");
                var relay = RelayConfiguration.load(daemon.configDir()).find(peer.repoId());
                return result(relay.map(r -> r.address() + (r.enabled() ? " enabled" : " disabled"))
                        .orElse("No relay configured"));
            }
            case "relay-add":
                return control(
                        daemon,
                        "peer-relay-add " + root + "\t" + value(form, "address") + "\t" + value(form, "credential")
                                + "\t" + value(form, "issuer"));
            case "relay-enable", "relay-disable", "relay-remove", "forget":
                return control(daemon, "peer-" + action + " " + root);
            case "backend": {
                String provider = value(form, "backend");
                if (BackendCatalog.form(provider).fields().isEmpty()) throw new EngineException("Unknown backend");
                var split = BackendCatalog.split(provider, form);
                if (!split.secrets().isEmpty())
                    throw new EngineException("Use a credentials file to attach this backend");
                String params = split.config().entrySet().stream()
                        .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                                + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                        .collect(Collectors.joining("&"));
                String credentials = form.getOrDefault("credentials", "").isBlank() ? "" : value(form, "credentials");
                return control(daemon, "peer-backend " + root + "\t" + provider + "\t\t" + credentials + "\t" + params);
            }
            default:
                break;
        }
        FolderAction operation = switch (action) {
            case "members" -> FolderAction.MEMBERS;
            case "checkpoint" -> FolderAction.CHECKPOINT;
            case "checkpoints" -> FolderAction.CHECKPOINTS;
            case "gc" -> FolderAction.GC;
            case "preview" -> FolderAction.PREVIEW;
            case "restore" -> FolderAction.RESTORE;
            default -> throw new IllegalArgumentException("Unknown administration action");
        };
        String[] args = operation == FolderAction.RESTORE
                ? new String[] {null, null, value(form, "into"), "false", form.getOrDefault("allowIncomplete", "false")}
                : new String[0];
        if (operation == FolderAction.RESTORE && !Path.of(args[2]).isAbsolute())
            throw new EngineException("Choose an absolute destination path");
        var response =
                operation == FolderAction.MEMBERS ? daemon.members(root) : daemon.handle(operation.request(root, args));
        if (response.size() != 2) throw new EngineException(response.getFirst().replaceFirst("^ERROR ", ""));
        String report = FolderAction.decode(response.get(1));
        if (!response.getFirst().equals("OK success")) throw new EngineException(report);
        return result(report);
    }
}
