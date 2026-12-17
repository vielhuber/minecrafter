package de.vielhuber.minecrafter;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Sends trade updates and a periodic status line to the configured player.
 *
 * Messages wait until the player is online, so nothing gets lost while they
 * are away. Status lines are rebuilt each time and never queued.
 */
public final class Reporter {
    private static final Logger log = LoggerFactory.getLogger(Reporter.class);
    private static final int MAX_QUEUE = 10;
    private static final int MAX_LENGTH = 220;

    private final Config config;
    private final BotMonitor monitor;
    private final MenuSession menu;
    private final Path statePath;
    private final Deque<String> queue = new ArrayDeque<>();

    private volatile boolean running = true;
    private long lastCheck;
    private long lastUpdate;
    private Thread worker;

    public Reporter(Config config, BotMonitor monitor, MenuSession menu, Path statePath) {
        this.config = config;
        this.monitor = monitor;
        this.menu = menu;
        this.statePath = statePath;
    }

    public void start() {
        worker = new Thread(this::loop, "reporter");
        worker.setDaemon(true);
        worker.start();
    }

    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
        }
    }

    /**
     * Queue a trade message for the configured player.
     */
    public void trade(String text) {
        if (!config.notify.enabled || text == null || text.isBlank()) {
            return;
        }
        synchronized (queue) {
            queue.addLast(plain(text));
            while (queue.size() > MAX_QUEUE) {
                queue.removeFirst();
            }
            log.info("Update vorgemerkt ({}/{}): {}", queue.size(), MAX_QUEUE, plain(text));
        }
    }

    private void loop() {
        while (running) {
            try {
                tick();
            } catch (RuntimeException e) {
                log.warn("Update-Fehler: {}", e.toString());
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void tick() {
        if (!config.notify.enabled) {
            return;
        }
        String player = target();
        if (player.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastCheck < 4000 || !monitor.online(player)) {
            return;
        }
        String message = null;
        synchronized (queue) {
            message = queue.pollFirst();
        }
        if (message == null) {
            long interval = Math.max(1, config.notify.interval_minutes) * 60_000L;
            if (now - lastUpdate < interval) {
                return;
            }
            message = status();
        }
        if (message == null || message.isBlank()) {
            return;
        }
        message = plain(message);
        if (message.length() > MAX_LENGTH) {
            message = message.substring(0, MAX_LENGTH);
        }
        String command = config.bot.dm_command == null || config.bot.dm_command.isBlank()
                ? "msg" : config.bot.dm_command;
        if (menu.command(command + " " + player + " " + message)) {
            lastCheck = now;
            if (message.startsWith("Update:")) {
                lastUpdate = now;
            }
            log.info("Update an {}: {}", player, message);
        }
    }

    private String status() {
        JsonObject state = readState();
        long balance = monitor.balanceValue();
        long today = 0;
        int open = 0;
        boolean enabled = false;
        if (state != null) {
            enabled = state.has("enabled") && state.get("enabled").getAsBoolean();
            if (state.has("sales") && state.get("sales").isJsonArray()) {
                String date = LocalDate.now().toString();
                for (JsonElement element : state.getAsJsonArray("sales")) {
                    if (element.isJsonObject()) {
                        JsonObject sale = element.getAsJsonObject();
                        String at = sale.has("at") ? sale.get("at").getAsString() : "";
                        if (at.startsWith(date) && sale.has("profit")) {
                            today += Math.round(sale.get("profit").getAsDouble());
                        }
                    }
                }
            }
            if (state.has("listings") && state.get("listings").isJsonArray()) {
                JsonArray listings = state.getAsJsonArray("listings");
                open = listings.size();
            }
        }
        if (balance <= 0) {
            return null;
        }
        return "Update: " + money(balance) + " auf dem Konto, " + money(today)
                + " heute verdient, " + open + " Angebote im Verkauf, Autotrader "
                + (enabled ? "laeuft." : "ist aus.");
    }

    private JsonObject readState() {
        if (!Files.isRegularFile(statePath)) {
            return null;
        }
        try {
            JsonElement root = JsonParser.parseString(Files.readString(statePath));
            return root.isJsonObject() ? root.getAsJsonObject() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private String target() {
        String configured = config.bot.teleport_to == null ? "" : config.bot.teleport_to.trim();
        return configured.replaceFirst("^@", "");
    }

    /**
     * Remove characters the server rejects inside commands.
     */
    private static String plain(String text) {
        return text.replace((char) 0xA0, ' ').replace((char) 0x2013, '-')
                .replace((char) 0x00B7, '-');
    }

    private static String money(long value) {
        return java.text.NumberFormat.getIntegerInstance(java.util.Locale.GERMANY).format(value)
                + "\u00A0$";
    }
}
