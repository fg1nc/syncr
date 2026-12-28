package io.fginc.syncr.cli;

import io.fginc.syncr.engine.Daemon;
import io.fginc.syncr.engine.Roots;
import java.awt.Color;
import java.awt.EventQueue;
import java.awt.Menu;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Portable desktop client. All blocking operations run off the event thread. */
public final class DesktopTray {
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final TrayIcon icon = new TrayIcon(image(Color.GRAY), "Syncr");
    private final MenuItem state = new MenuItem("Connecting…");
    private final MenuItem toggle = new MenuItem("Start syncing");
    private final Menu login = new Menu("Start at login");
    private final java.util.List<MenuItem> folderActions = new java.util.ArrayList<>();
    private boolean running;

    public static void main(String[] args) throws Exception {
        var config = Roots.ensureConfigDirectory(Roots.configDirectory());
        boolean attach = java.util.Arrays.asList(args).contains("--attach");
        if (!SystemTray.isSupported()) {
            fallback(attach);
            return;
        }
        try (var channel = FileChannel.open(
                        config.resolve("tray.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var lock = channel.tryLock()) {
            if (lock == null) return;
            var done = new java.util.concurrent.CountDownLatch(1);
            try {
                EventQueue.invokeAndWait(() -> new DesktopTray().show(attach, done));
            } catch (java.lang.reflect.InvocationTargetException e) {
                if (!(e.getCause() instanceof IllegalStateException failure)
                        || !(failure.getCause() instanceof java.awt.AWTException)) throw e;
                fallback(attach);
                return;
            }
            done.await();
        }
    }

    private static void fallback(boolean attach) {
        if (!attach) {
            System.err.println("System tray unavailable, opening the Syncr dashboard.");
            SyncrCli.commandLine()
                    .setOut(new PrintWriter(java.io.Writer.nullWriter()))
                    .execute("ui", "--open");
        }
    }

    private void show(boolean attach, java.util.concurrent.CountDownLatch done) {
        var menu = new PopupMenu();
        state.setEnabled(false);
        menu.add(state);
        menu.addSeparator();
        item(menu, "Open Syncr", () -> run("ui", "--open"));
        folderActions.add(item(menu, "Sync now", () -> run("daemon", "sync")));
        folderActions.add(item(menu, "Pause all", () -> run("daemon", "pause")));
        folderActions.add(item(menu, "Resume all", () -> run("daemon", "resume")));
        folderActions.forEach(item -> item.setEnabled(false));
        toggle.addActionListener(event -> run("daemon", running ? "stop" : "start"));
        menu.add(toggle);
        toggle.setEnabled(false);
        item(login, "Off", () -> run("daemon", "login", "off"));
        item(login, "Background only", () -> run("daemon", "login", "background"));
        item(login, "Background and icon", () -> run("daemon", "login", "desktop"));
        menu.add(login);
        menu.addSeparator();
        item(menu, "Quit icon", () -> {
            SystemTray.getSystemTray().remove(icon);
            worker.shutdown();
            done.countDown();
        });
        icon.setPopupMenu(menu);
        icon.setImageAutoSize(true);
        icon.addActionListener(event -> run("ui", "--open"));
        try {
            SystemTray.getSystemTray().add(icon);
        } catch (java.awt.AWTException e) {
            throw new IllegalStateException("Cannot create tray icon", e);
        }
        if (!attach) run("daemon", "start");
        worker.scheduleWithFixedDelay(this::refresh, 0, 3, TimeUnit.SECONDS);
        worker.scheduleWithFixedDelay(this::refreshLogin, 0, 30, TimeUnit.SECONDS);
    }

    private void refreshLogin() {
        try {
            String mode = Startup.configure(null).mode();
            EventQueue.invokeLater(() -> {
                login.setLabel("Start at login (" + mode + ")");
                login.setEnabled(true);
            });
        } catch (java.io.IOException e) {
            EventQueue.invokeLater(() -> {
                login.setLabel("Start at login (unavailable)");
                login.setEnabled(false);
            });
        }
    }

    private static MenuItem item(Menu menu, String label, Runnable action) {
        var item = new MenuItem(label);
        item.addActionListener(event -> action.run());
        menu.add(item);
        return item;
    }

    private void run(String... args) {
        worker.execute(() -> {
            var errors = new StringWriter();
            int exit = SyncrCli.commandLine()
                    .setOut(new PrintWriter(java.io.Writer.nullWriter()))
                    .setErr(new PrintWriter(errors))
                    .execute(args);
            if (exit != 0)
                EventQueue.invokeLater(
                        () -> icon.displayMessage("Syncr", errors.toString(), TrayIcon.MessageType.ERROR));
            if (args.length > 1 && args[1].equals("login")) refreshLogin();
            refresh();
        });
    }

    private void refresh() {
        try {
            var client = Daemon.connect(Roots.configDirectory());
            String message = client.isEmpty()
                    ? "Stopped"
                    : client.get().call("tray-status").getFirst().substring(3);
            EventQueue.invokeLater(() -> update(client.isPresent(), message));
        } catch (Exception e) {
            EventQueue.invokeLater(() -> update(true, "Service unavailable"));
        }
    }

    private void update(boolean active, String message) {
        running = active;
        state.setLabel(message);
        boolean available = !message.equals("Service unavailable");
        toggle.setEnabled(available);
        folderActions.forEach(item -> item.setEnabled(available && active && !message.equals("No folders")));
        toggle.setLabel(active ? "Stop syncing" : "Start syncing");
        icon.setToolTip("Syncr · " + message);
        icon.setImage(image(
                switch (message) {
                    case "Stopped", "No folders" -> Color.GRAY;
                    case "Watching" -> new Color(0x16956B);
                    case "Syncing", "Opening folders" -> new Color(0x3674DF);
                    default -> new Color(0xD97706);
                }));
    }

    private static BufferedImage image(Color color) {
        var result = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        var g = result.createGraphics();
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(color);
            g.fillOval(0, 0, 32, 32);
            g.setColor(Color.WHITE);
            g.setStroke(new java.awt.BasicStroke(3));
            g.drawArc(7, 7, 18, 18, 15, 140);
            g.drawArc(7, 7, 18, 18, 195, 140);
            g.fillPolygon(new int[] {4, 5, 13}, new int[] {6, 16, 12}, 3);
            g.fillPolygon(new int[] {28, 27, 19}, new int[] {26, 16, 20}, 3);
        } finally {
            g.dispose();
        }
        return result;
    }
}
