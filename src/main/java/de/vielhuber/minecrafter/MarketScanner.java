package de.vielhuber.minecrafter;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Turns the market feed into ranked opportunities and alerts for the live view.
 *
 * Net margins follow the HugoSMP fees: 1 % listing plus 1-3 % sales tax in the
 * auction house, 1 % order fee plus 1-3 % delivery tax for orders.
 */
public final class MarketScanner {
    private static final Logger log = LoggerFactory.getLogger(MarketScanner.class);

    private static final double MIN_DIRECT_MARGIN = 0.12;
    private static final double MIN_WHOLESALE_MARGIN = 0.20;
    private static final double MAX_MARGIN = 3.00;
    private static final double MIN_ORDER_SHARE = 0.10;
    private static final double MAX_ORDER_FACTOR = 5.0;
    private static final double MAX_MEDIAN_FACTOR = 5.0;
    private static final long MAX_AGE_SECONDS = 86_400;
    private static final int MIN_DIRECT_SELLERS = 3;
    private static final int MIN_DIRECT_BUYERS = 2;
    private static final int MIN_WHOLESALE_SELLERS = 5;
    private static final int MIN_WHOLESALE_BUYERS = 3;
    private static final double DIRECT_ALERT_MARGIN = 0.20;
    private static final double ORDER_ALERT_SHARE = 0.50;
    private static final double DROP_ALERT = 0.20;
    private static final int MAX_OPPORTUNITIES = 40;
    private static final int MAX_ALERTS = 40;
    private static final int MAX_DROPS = 20;

    private final Config.Market settings;
    private final BotMonitor monitor;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final Map<String, Double> lastPrice = new HashMap<>();
    private final Deque<JsonObject> drops = new ArrayDeque<>();
    private volatile boolean running = true;
    private JsonObject snapshot = status(false, "Marktdaten werden geladen", "");
    private long observedAt;

    public MarketScanner(Config.Market settings, BotMonitor monitor) {
        this.settings = settings;
        this.monitor = monitor;
    }

    public void start() {
        Thread thread = new Thread(this::loop, "market");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
    }

    public JsonObject snapshot() {
        return snapshot;
    }

    private void loop() {
        while (running) {
            refresh();
            try {
                TimeUnit.SECONDS.sleep(settings.refresh_seconds);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void refresh() {
        try {
            Feed feed = load();
            observedAt = System.currentTimeMillis();
            List<Opportunity> opportunities = new ArrayList<>();
            Map<String, Integer> excluded = new HashMap<>();
            JsonArray alerts = new JsonArray();

            for (FeedItem item : feed.items()) {
                String reason = reject(item, observedAt);
                if (reason != null) {
                    excluded.merge(reason, 1, Integer::sum);
                    continue;
                }
                Opportunity opportunity = assess(item);
                double minimum = opportunity.direct ? MIN_DIRECT_MARGIN : MIN_WHOLESALE_MARGIN;
                if (opportunity.margin < minimum) {
                    excluded.merge("Marge unter Mindestwert", 1, Integer::sum);
                    continue;
                }
                if (opportunity.margin > MAX_MARGIN) {
                    excluded.merge("Marge über 300 %", 1, Integer::sum);
                    continue;
                }
                opportunities.add(opportunity);
            }

            opportunities.sort(Comparator.comparingDouble(Opportunity::profit).reversed());
            if (opportunities.size() > MAX_OPPORTUNITIES) {
                opportunities = opportunities.subList(0, MAX_OPPORTUNITIES);
            }

            for (Opportunity opportunity : opportunities) {
                if (opportunity.direct && opportunity.margin >= DIRECT_ALERT_MARGIN) {
                    addAlert(alerts, "Manuelle Direkt-Arbitrage", String.format(
                            "%s: +%.1f %% netto, AH %s $ gegen Order %s $",
                            opportunity.name, opportunity.margin * 100,
                            format(opportunity.ahPrice), format(opportunity.orderPrice)));
                }
                if (opportunity.orderPrice <= opportunity.ahPrice * ORDER_ALERT_SHARE) {
                    addAlert(alerts, "Order weit unter AH", String.format(
                            "%s: Order %s $ liegt %.0f %% unter dem AH-Preis %s $",
                            opportunity.name, format(opportunity.orderPrice),
                            (1 - opportunity.orderPrice / opportunity.ahPrice) * 100,
                            format(opportunity.ahPrice)));
                }
            }
            for (JsonObject drop : drops) {
                addAlert(alerts, "Preisrutsch", drop.get("text").getAsString());
            }

            snapshot = result(feed, feed.items(), opportunities, alerts, excluded);
            monitor.market(snapshot);
            write(snapshot);
        } catch (IOException | InterruptedException | RuntimeException e) {
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            log.warn("Marktdaten nicht verfügbar: {}", message);
            snapshot = status(false, "Keine Marktdaten: " + message, "");
            monitor.market(snapshot);
            write(snapshot);
        }
    }

    private Feed load() throws IOException, InterruptedException {
        String note = "";
        if (settings.url != null && !settings.url.isBlank()) {
            try {
                String body = fetch(settings.url);
                return new Feed(parse(body), settings.url, "");
            } catch (IOException | InterruptedException e) {
                note = "API nicht erreichbar (" + e.getMessage() + "), Snapshot verwendet";
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        Path path = Path.of(settings.snapshot);
        if (!Files.isRegularFile(path)) {
            throw new IOException(note.isEmpty()
                    ? "keine API und keine Snapshot-Datei " + path
                    : note + " und keine Snapshot-Datei " + path);
        }
        String modified = LocalDateTime.ofInstant(Files.getLastModifiedTime(path).toInstant(),
                        ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"));
        return new Feed(parse(Files.readString(path, StandardCharsets.UTF_8)), path.toString(),
                note.isEmpty() ? "Stand " + modified : note);
    }

    private String fetch(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                .header("Accept", "application/json, text/plain, */*")
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode());
        }
        return response.body();
    }

    private List<FeedItem> parse(String body) {
        JsonElement root = JsonParser.parseString(body);
        JsonArray entries;
        if (root.isJsonArray()) {
            entries = root.getAsJsonArray();
        } else if (root.isJsonObject() && root.getAsJsonObject().has("items")) {
            entries = root.getAsJsonObject().getAsJsonArray("items");
        } else {
            throw new IllegalArgumentException("Format der Marktdaten nicht erkannt");
        }

        List<FeedItem> items = new ArrayList<>();
        for (JsonElement element : entries) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject json = element.getAsJsonObject();
            String key = string(json, "item", string(json, "key", ""));
            if (key.isEmpty()) {
                continue;
            }
            items.add(new FeedItem(
                    key,
                    string(json, "name", key.replace("minecraft:", "")),
                    number(json, "ah_price", 0),
                    number(json, "order_price", 0),
                    (int) number(json, "ah_sellers", 0),
                    (int) number(json, "order_buyers", 0),
                    optional(json, "median_7d"),
                    timestamp(json)));
        }
        return items;
    }

    private String reject(FeedItem item, long now) {
        if (item.ahPrice <= 0 || item.orderPrice <= 0) {
            return "ungültiger Preis";
        }
        if (item.orderPrice < item.ahPrice * MIN_ORDER_SHARE) {
            return "1-$-Order";
        }
        if (item.orderPrice > item.ahPrice * MAX_ORDER_FACTOR) {
            return "absurde Order";
        }
        if (item.median != null && item.median > 0
                && Math.max(item.ahPrice, item.orderPrice) > item.median * MAX_MEDIAN_FACTOR) {
            return "über 5-fachem Median";
        }
        if (now - item.updatedAt > MAX_AGE_SECONDS * 1000) {
            return "älter als 24 Stunden";
        }
        boolean direct = item.orderPrice > item.ahPrice;
        int sellers = direct ? MIN_DIRECT_SELLERS : MIN_WHOLESALE_SELLERS;
        int buyers = direct ? MIN_DIRECT_BUYERS : MIN_WHOLESALE_BUYERS;
        if (item.sellers < sellers || item.buyers < buyers) {
            return "zu dünnes Buch";
        }
        return null;
    }

    private Opportunity assess(FeedItem item) {
        boolean direct = item.orderPrice > item.ahPrice;
        double cost;
        double revenue;
        if (direct) {
            cost = item.ahPrice;
            revenue = item.orderPrice * (1 - tax(item.orderPrice));
        } else {
            cost = item.orderPrice * 1.01;
            revenue = item.ahPrice * (1 - 0.01 - tax(item.ahPrice));
        }
        double margin = (revenue - cost) / cost;

        Double previous = lastPrice.put(item.key, item.ahPrice);
        if (previous != null && previous > 0 && item.ahPrice < previous * (1 - DROP_ALERT)) {
            JsonObject drop = new JsonObject();
            drop.addProperty("text", String.format("%s: AH-Preis von %s $ auf %s $ gefallen",
                    item.name, format(previous), format(item.ahPrice)));
            drops.addFirst(drop);
            while (drops.size() > MAX_DROPS) {
                drops.removeLast();
            }
        }

        return new Opportunity(item.key, item.name, direct, item.ahPrice, item.orderPrice,
                revenue - cost, margin, item.sellers, item.buyers,
                Math.max(0, (observedAt - item.updatedAt) / 1000), item.updatedAt);
    }

    /**
     * Apply the fee tier of the auction house and the order system.
     */
    private static double tax(double value) {
        if (value <= 10_000) {
            return 0.01;
        }
        if (value <= 1_000_000) {
            return 0.02;
        }
        return 0.03;
    }

    private JsonObject result(Feed feed, List<FeedItem> items, List<Opportunity> opportunities,
                              JsonArray alerts, Map<String, Integer> excluded) {
        JsonObject json = status(true, "", feed.note());
        json.addProperty("source", feed.source());
        json.addProperty("observed_at", LocalDateTime.now().withNano(0).toString());
        json.addProperty("items", items.size());

        JsonObject counts = new JsonObject();
        for (Map.Entry<String, Integer> entry : excluded.entrySet()) {
            counts.addProperty(entry.getKey(), entry.getValue());
        }
        json.add("excluded", counts);

        JsonArray list = new JsonArray();
        for (Opportunity opportunity : opportunities) {
            list.add(opportunity.json());
        }
        json.add("opportunities", list);
        json.add("alerts", alerts);
        return json;
    }

    private void addAlert(JsonArray alerts, String kind, String text) {
        for (JsonElement element : alerts) {
            if (text.equals(element.getAsJsonObject().get("text").getAsString())) {
                return;
            }
        }
        if (alerts.size() >= MAX_ALERTS) {
            return;
        }
        JsonObject alert = new JsonObject();
        alert.addProperty("kind", kind);
        alert.addProperty("text", text);
        alerts.add(alert);
    }

    private void write(JsonObject json) {
        Path path = Path.of("run", "opportunities.json");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, json.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Opportunity-Liste konnte nicht gespeichert werden: {}", e.getMessage());
        }
    }

    private static JsonObject status(boolean ok, String error, String note) {
        JsonObject json = new JsonObject();
        json.addProperty("ok", ok);
        json.addProperty("error", error);
        json.addProperty("note", note);
        json.add("opportunities", new JsonArray());
        json.add("alerts", new JsonArray());
        return json;
    }

    private static String string(JsonObject json, String key, String fallback) {
        JsonElement element = json.get(key);
        return element == null || element.isJsonNull() ? fallback : element.getAsString();
    }

    private static double number(JsonObject json, String key, double fallback) {
        JsonElement element = json.get(key);
        return element == null || element.isJsonNull() ? fallback : element.getAsDouble();
    }

    private static Double optional(JsonObject json, String key) {
        JsonElement element = json.get(key);
        return element == null || element.isJsonNull() ? null : element.getAsDouble();
    }

    private static long timestamp(JsonObject json) {
        JsonElement element = json.get("updated_at");
        if (element == null || element.isJsonNull()) {
            return System.currentTimeMillis();
        }
        if (element.getAsJsonPrimitive().isNumber()) {
            long value = element.getAsLong();
            return value < 10_000_000_000L ? value * 1000 : value;
        }
        String raw = element.getAsString();
        try {
            return Instant.parse(raw).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // fall through to offset formats
        }
        try {
            return OffsetDateTime.parse(raw).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            return System.currentTimeMillis();
        }
    }

    private static String format(double value) {
        return String.format("%,.0f", value).replace(',', '.');
    }

    private record Feed(List<FeedItem> items, String source, String note) {
    }

    private record FeedItem(String key, String name, double ahPrice, double orderPrice,
                            int sellers, int buyers, Double median, long updatedAt) {
    }

    private record Opportunity(String key, String name, boolean direct, double ahPrice,
                               double orderPrice, double profit, double margin, int sellers,
                               int buyers, long ageSeconds, long updatedAt) {
        JsonObject json() {
            JsonObject json = new JsonObject();
            json.addProperty("item", key);
            json.addProperty("name", name);
            json.addProperty("direction", direct ? "Direkt" : "Wholesale");
            json.addProperty("ah_price", ahPrice);
            json.addProperty("order_price", orderPrice);
            json.addProperty("net", profit);
            json.addProperty("margin", margin);
            json.addProperty("sellers", sellers);
            json.addProperty("buyers", buyers);
            json.addProperty("age_seconds", ageSeconds);
            json.addProperty("updated_at", updatedAt);
            return json;
        }
    }
}
