package de.vielhuber.minecrafter;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Appends a money snapshot every few minutes so the dashboard can draw a history.
 */
public final class MoneyHistory {
    private static final Logger log = LoggerFactory.getLogger(MoneyHistory.class);
    private static final Path STATE = Path.of("run", "history.json");
    private static final long INTERVAL_MILLIS = 5 * 60_000L;
    private static final int MAX_POINTS = 5000;

    private final BotMonitor monitor;
    private final Autotrader trader;
    private final Deque<JsonObject> points = new ArrayDeque<>();

    private volatile boolean running = true;
    private long lastPoint;
    private Thread worker;

    public MoneyHistory(BotMonitor monitor, Autotrader trader) {
        this.monitor = monitor;
        this.trader = trader;
        load();
    }

    public void start() {
        worker = new Thread(this::loop, "history");
        worker.setDaemon(true);
        worker.start();
    }

    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
        }
    }

    private void loop() {
        while (running) {
            try {
                tick();
            } catch (RuntimeException e) {
                log.warn("Verlauf-Fehler: {}", e.toString());
            }
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void tick() {
        long now = System.currentTimeMillis();
        if (now - lastPoint < INTERVAL_MILLIS) {
            return;
        }
        long balance = monitor.balanceValue();
        if (balance <= 0) {
            return;
        }
        JsonObject state = trader.state();
        long tied = Math.round(number(state, "open_cost"));
        long book = Math.round(number(state, "book_profit"));
        long realized = Math.round(number(state, "realized_total"));

        JsonObject point = new JsonObject();
        point.addProperty("at", LocalDateTime.now().withNano(0).toString());
        point.addProperty("balance", balance);
        point.addProperty("tied", tied);
        point.addProperty("book", book);
        point.addProperty("realized", realized);
        point.addProperty("wealth", balance + tied);

        synchronized (points) {
            points.addLast(point);
            while (points.size() > MAX_POINTS) {
                points.removeFirst();
            }
        }
        lastPoint = now;
        save();
    }

    private void load() {
        if (!Files.isRegularFile(STATE)) {
            return;
        }
        try {
            JsonElement root = JsonParser.parseString(Files.readString(STATE));
            if (!root.isJsonObject() || !root.getAsJsonObject().has("points")) {
                return;
            }
            JsonArray array = root.getAsJsonObject().getAsJsonArray("points");
            synchronized (points) {
                for (JsonElement element : array) {
                    if (element.isJsonObject()) {
                        JsonObject point = element.getAsJsonObject();
                        // older points still carried the book profit, recompute them
                        point.addProperty("wealth", Math.round(number(point, "balance"))
                                + Math.round(number(point, "tied")));
                        points.addLast(point);
                    }
                }
            }
            if (!points.isEmpty()) {
                JsonObject last = points.peekLast();
                lastPoint = System.currentTimeMillis();
                log.info("Geld-Verlauf geladen ({} Punkte).", points.size());
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Geld-Verlauf konnte nicht geladen werden: {}", e.toString());
        }
    }

    private void save() {
        JsonObject root = new JsonObject();
        JsonArray array = new JsonArray();
        synchronized (points) {
            for (JsonObject point : points) {
                array.add(point);
            }
        }
        root.add("points", array);
        try {
            Files.createDirectories(STATE.toAbsolutePath().getParent());
            Path temporary = STATE.resolveSibling(STATE.getFileName() + ".tmp");
            Files.writeString(temporary, root.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, STATE, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(temporary, STATE, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warn("Geld-Verlauf konnte nicht gespeichert werden: {}", e.toString());
        }
    }

    private static double number(JsonObject json, String key) {
        try {
            return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsDouble() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
