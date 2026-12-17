package de.vielhuber.minecrafter;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads auctions and orders from the in-game menus and writes the scanner feed.
 *
 * Only read-only menus are opened and closed. Nothing is bought, sold or listed.
 */
public final class MarketReader {
    private static final Logger log = LoggerFactory.getLogger(MarketReader.class);
    private static final int CONTENT_SLOTS = 45;
    private static final long WINDOW_TIMEOUT_MILLIS = 8000;
    private static final long BETWEEN_WINDOWS_MILLIS = 700;
    private static final long FIRST_SCAN_DELAY_MILLIS = 20_000;
    private static final long HISTORY_MILLIS = 7L * 24 * 3600 * 1000;
    private static final long FEED_ITEM_MAX_AGE_MILLIS = 6L * 3600 * 1000;
    private static final Pattern PRICE = Pattern.compile("(?:Preis|Preis pro Stück):\\s*\\$([0-9.,]+)");
    private static final Pattern SELLER = Pattern.compile("Verkäufer:\\s*(.+)");
    private static final Pattern ORDER_OWNER = Pattern.compile("Order von\\s+(.+)");

    private final Config.Market settings;
    private final BotMonitor monitor;
    private final MenuSession menu;
    private final Map<String, Deque<long[]>> history;
    private final List<String> extraTerms;
    private int cursor;
    private volatile boolean running = true;
    private Thread thread;

    public MarketReader(Config.Market settings, BotMonitor monitor, MenuSession menu) {
        this.settings = settings;
        this.monitor = monitor;
        this.menu = menu;
        this.history = new HashMap<>();
        this.extraTerms = loadExtraTerms();
        this.cursor = loadCursor();
    }

    public void start() {
        thread = new Thread(this::loop, "market-reader");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void loop() {
        boolean first = true;
        while (running) {
            if (!menu.online()) {
                first = true;
                sleep(2000);
                continue;
            }
            if (first) {
                sleep(FIRST_SCAN_DELAY_MILLIS);
                first = false;
            }
            boolean completed = false;
            try {
                completed = scan();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.warn("Markt konnte nicht gelesen werden: {}", e.toString());
            }
            sleep(completed ? Math.max(1, settings.scan_minutes) * 60_000L : 60_000L);
        }
    }

    private boolean scan() throws InterruptedException {
        List<String> watchlist = settings.watchlist;
        if (watchlist == null || watchlist.isEmpty()) {
            return false;
        }
        List<String> terms = scanTerms(watchlist);
        log.info("Marktleser startet Lauf mit {} Begriffen ({} aus der Watchlist, {} rotierend).",
                terms.size(), watchlist.size(), terms.size() - watchlist.size());
        loadHistory();
        List<JsonObject> records = new ArrayList<>();
        for (String term : terms) {
            if (!menu.online()) {
                log.info("Marktleser unterbrochen, neuer Versuch in einer Minute.");
                return false;
            }
            menu.lock();
            try {
                Map<Integer, List<Auction>> auctions = readAuctions(term);
                Map<Integer, List<Order>> orders = readOrders(term);
                if (auctions.isEmpty() || orders.isEmpty()) {
                    log.info("Markt: für \"{}\" fehlen Auktionen oder Orders.", term);
                    continue;
                }
                for (int itemId : auctions.keySet()) {
                    List<Order> matching = orders.get(itemId);
                    if (matching == null || matching.isEmpty()) {
                        continue;
                    }
                    JsonObject record = join(term, itemId, auctions.get(itemId), matching);
                    if (record != null) {
                        records.add(record);
                    }
                }
            } finally {
                menu.unlock();
            }
        }

        writeFeed(records);
        saveHistory();
        log.info("Markt gelesen: {} Items aus {} Suchbegriffen.", records.size(), terms.size());
        return true;
    }

    private Map<Integer, List<Auction>> readAuctions(String term)
            throws InterruptedException {
        MenuSession.Window window = open("ah " + term);
        Map<Integer, List<Auction>> result = new TreeMap<>();
        if (window == null) {
            return result;
        }
        window = lowestPriceFirst(window);
        if (window == null) {
            return result;
        }
        if (!searchActive(window, term)) {
            log.info("Auktionssuche für \"{}\" nicht aktiv, übersprungen.", term);
            return result;
        }
        for (GuiWindow.Item item : window.items()) {
            if (item.slot() >= CONTENT_SLOTS || item.amount() <= 0) {
                continue;
            }
            Double price = price(item.lore());
            if (price == null) {
                continue;
            }
            String seller = match(item.lore(), SELLER);
            result.computeIfAbsent(item.itemId(), key -> new ArrayList<>())
                    .add(new Auction(price / item.amount(), seller, item.amount()));
        }
        close(window);
        return result;
    }

    /**
     * Switch the auction sort to the lowest price so the first page shows real offers.
     */
    private MenuSession.Window lowestPriceFirst(MenuSession.Window window) throws InterruptedException {
        for (int attempt = 0; attempt < 4; attempt++) {
            GuiWindow.Item filter = window.item(49);
            if (filter == null) {
                return window;
            }
            boolean sorted = filter.lore().stream()
                    .map(line -> line.trim().toLowerCase())
                    .anyMatch(line -> line.startsWith("> niedrigster preis"));
            if (sorted) {
                return window;
            }
            menu.click(window, 49, false);
            MenuSession.Window next = menu.await(3000);
            if (next == null) {
                return window;
            }
            if (next.containerId() != window.containerId()) {
                return null;
            }
            window = next;
        }
        return window;
    }

    private Map<Integer, List<Order>> readOrders(String term)
            throws InterruptedException {
        MenuSession.Window window = open("order " + term);
        Map<Integer, List<Order>> result = new TreeMap<>();
        if (window == null) {
            return result;
        }
        if (!searchActive(window, term)) {
            log.info("Ordersuche für \"{}\" nicht aktiv, übersprungen.", term);
            return result;
        }
        for (GuiWindow.Item item : window.items()) {
            if (item.slot() >= CONTENT_SLOTS) {
                continue;
            }
            Double price = price(item.lore());
            if (price == null) {
                continue;
            }
            String owner = match(item.name(), ORDER_OWNER);
            String name = item.lore().isEmpty() ? "" : item.lore().get(0);
            result.computeIfAbsent(item.itemId(), key -> new ArrayList<>())
                    .add(new Order(name, price, owner));
        }
        close(window);
        return result;
    }

    /**
     * Curated watchlist plus the next slice of the rotating item list.
     */
    private List<String> scanTerms(List<String> watchlist) {
        List<String> terms = new ArrayList<>(watchlist);
        if (extraTerms.isEmpty() || settings.scan_batch <= 0) {
            return terms;
        }
        int size = extraTerms.size();
        for (int i = 0; i < settings.scan_batch; i++) {
            String term = extraTerms.get(cursor % size);
            cursor = (cursor + 1) % size;
            boolean known = terms.stream().anyMatch(existing -> existing.equalsIgnoreCase(term));
            if (!known) {
                terms.add(term);
            }
        }
        saveCursor();
        return terms;
    }

    private List<String> loadExtraTerms() {
        try {
            URL resource = MarketReader.class.getResource("/market/items.txt");
            if (resource == null) {
                return List.of();
            }
            try (InputStream input = resource.openStream()) {
                return new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)).lines()
                        .map(String::trim)
                        .filter(line -> !line.isEmpty())
                        .distinct()
                        .toList();
            }
        } catch (IOException e) {
            log.warn("Item-Liste konnte nicht gelesen werden: {}", e.toString());
            return List.of();
        }
    }

    private int loadCursor() {
        try {
            Path path = Path.of("run/watchlist-cursor.txt");
            if (!Files.isRegularFile(path)) {
                return 0;
            }
            return Integer.parseInt(Files.readString(path).trim());
        } catch (RuntimeException | IOException e) {
            return 0;
        }
    }

    private void saveCursor() {
        try {
            Path path = Path.of("run/watchlist-cursor.txt");
            Files.createDirectories(path.getParent());
            Files.writeString(path, String.valueOf(cursor));
        } catch (IOException e) {
            log.warn("Watchlist-Position konnte nicht gespeichert werden: {}", e.toString());
        }
    }

    private MenuSession.Window open(String command) throws InterruptedException {
        log.info("Lese Markt: /{}", command);
        MenuSession.Window window = menu.open(command);
        if (window == null) {
            log.warn("Menü für /{} wurde nicht geöffnet.", command);
            return null;
        }
        return window;
    }

    private void close(MenuSession.Window window) throws InterruptedException {
        menu.close(window);
        Thread.sleep(BETWEEN_WINDOWS_MILLIS);
    }

    private static boolean searchActive(MenuSession.Window window, String term) {
        for (GuiWindow.Item item : window.items()) {
            if (item.slot() != 46) {
                continue;
            }
            for (String line : item.lore()) {
                if (line.startsWith("Aktiv:")) {
                    return normalize(line.substring("Aktiv:".length())).equals(normalize(term));
                }
            }
        }
        return false;
    }

    private static String normalize(String value) {
        return value.strip().toLowerCase().replace('_', ' ').replaceAll("\\s+", " ");
    }

    /**
     * Combine the cheapest auction with the best order for one item.
     */
    private JsonObject join(String term, int itemId, List<Auction> auctions, List<Order> orders) {
        Auction cheapest = auctions.stream()
                .min(java.util.Comparator.comparingDouble(Auction::price))
                .orElse(null);
        double ahPrice = cheapest == null ? 0 : cheapest.price();
        double nextPrice = auctions.stream()
                .mapToDouble(Auction::price)
                .filter(price -> price > ahPrice + 0.001)
                .min()
                .orElse(0);
        double orderPrice = orders.stream().mapToDouble(Order::price).max().orElse(0);
        if (ahPrice <= 0 || orderPrice <= 0) {
            return null;
        }

        long sellers = auctions.stream().map(Auction::seller).filter(s -> !s.isBlank()).distinct().count();
        long buyers = orders.stream().map(Order::buyer).filter(b -> !b.isBlank()).distinct().count();
        if (sellers < 1 || buyers < 1) {
            return null;
        }

        String name = orders.stream().map(Order::name)
                .filter(n -> !n.isBlank() && !n.startsWith("Order von"))
                .findFirst()
                .orElse(term);
        if (!name.equals(term)) {
            monitor.learnedName(itemId, name);
        }
        String key = "id:" + itemId;
        recordHistory(key, ahPrice);

        JsonObject record = new JsonObject();
        record.addProperty("item", key);
        record.addProperty("name", name);
        record.addProperty("term", term);
        record.addProperty("ah_price", round(ahPrice));
        record.addProperty("ah_amount", cheapest == null ? 0 : cheapest.amount());
        record.addProperty("ah_next_price", round(nextPrice));
        record.addProperty("ah_seller", cheapest == null ? "" : cheapest.seller());
        record.addProperty("order_price", round(orderPrice));
        record.addProperty("ah_sellers", sellers);
        record.addProperty("order_buyers", buyers);
        Double median = median(key);
        if (median != null) {
            record.addProperty("median_7d", round(median));
        }
        record.addProperty("updated_at", Instant.now().toString());
        return record;
    }

    /**
     * Merge the current run into the feed so one scan keeps the prices of all earlier runs.
     */
    private void writeFeed(List<JsonObject> records) {
        Map<String, JsonObject> merged = new LinkedHashMap<>();
        Path path = Path.of(settings.snapshot);
        long cutoff = System.currentTimeMillis() - FEED_ITEM_MAX_AGE_MILLIS;
        if (Files.isRegularFile(path)) {
            try {
                JsonElement root = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
                if (root.isJsonObject() && root.getAsJsonObject().has("items")) {
                    for (JsonElement element : root.getAsJsonObject().getAsJsonArray("items")) {
                        if (!element.isJsonObject()) {
                            continue;
                        }
                        JsonObject item = element.getAsJsonObject();
                        if (item.has("item") && item.has("updated_at")
                                && timestamp(item.get("updated_at").getAsString()) >= cutoff) {
                            merged.put(item.get("item").getAsString(), item);
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                log.warn("Vorheriger Marktfeed konnte nicht gelesen werden: {}", e.toString());
            }
        }
        for (JsonObject record : records) {
            merged.put(record.get("item").getAsString(), record);
        }

        JsonObject feed = new JsonObject();
        feed.addProperty("generated_at", LocalDateTime.now().withNano(0).toString());
        JsonArray items = new JsonArray();
        for (JsonObject item : merged.values()) {
            items.add(item);
        }
        feed.add("items", items);

        try {
            Files.createDirectories(path.toAbsolutePath().getParent());
            Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(temporary, feed.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warn("Marktfeed konnte nicht geschrieben werden: {}", e.getMessage());
        }
    }

    private static long timestamp(String value) {
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private void loadHistory() {
        history.clear();
        Path path = Path.of("run", "market-history.json");
        if (!Files.isRegularFile(path)) {
            return;
        }
        try {
            JsonElement root = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
            for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject().entrySet()) {
                Deque<long[]> points = new ArrayDeque<>();
                for (JsonElement point : entry.getValue().getAsJsonArray()) {
                    JsonArray pair = point.getAsJsonArray();
                    points.add(new long[]{pair.get(0).getAsLong(), pair.get(1).getAsLong()});
                }
                history.put(entry.getKey(), points);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Preisverlauf konnte nicht gelesen werden: {}", e.getMessage());
        }
    }

    private void recordHistory(String key, double price) {
        Deque<long[]> points = history.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        points.addLast(new long[]{System.currentTimeMillis(), Math.round(price * 100)});
        long threshold = System.currentTimeMillis() - HISTORY_MILLIS;
        while (!points.isEmpty() && points.peekFirst()[0] < threshold) {
            points.removeFirst();
        }
    }

    private Double median(String key) {
        Deque<long[]> points = history.get(key);
        if (points == null || points.isEmpty()) {
            return null;
        }
        List<Long> values = new ArrayList<>(points.stream().map(p -> p[1]).toList());
        values.sort(Long::compareTo);
        int middle = values.size() / 2;
        long cents = values.size() % 2 == 0
                ? (values.get(middle - 1) + values.get(middle)) / 2
                : values.get(middle);
        return cents / 100.0;
    }

    private void saveHistory() {
        JsonObject root = new JsonObject();
        for (Map.Entry<String, Deque<long[]>> entry : history.entrySet()) {
            JsonArray points = new JsonArray();
            for (long[] point : entry.getValue()) {
                JsonArray pair = new JsonArray();
                pair.add(point[0]);
                pair.add(point[1]);
                points.add(pair);
            }
            root.add(entry.getKey(), points);
        }
        Path path = Path.of("run", "market-history.json");
        try {
            Files.createDirectories(path.toAbsolutePath().getParent());
            Files.writeString(path, root.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Preisverlauf konnte nicht gespeichert werden: {}", e.getMessage());
        }
    }

    private static Double price(List<String> lore) {
        for (String line : lore) {
            Matcher matcher = PRICE.matcher(line);
            if (matcher.find()) {
                return money(matcher.group(1));
            }
        }
        return null;
    }

    private static String match(List<String> lore, Pattern pattern) {
        for (String line : lore) {
            Matcher matcher = pattern.matcher(line);
            if (matcher.find()) {
                return matcher.group(1).strip();
            }
        }
        return "";
    }

    private static String match(String text, Pattern pattern) {
        Matcher matcher = pattern.matcher(text == null ? "" : text);
        return matcher.find() ? matcher.group(1).strip() : "";
    }

    /**
     * Parse prices such as 29.410 or 1,234,567 without decimal fractions.
     */
    private static double money(String raw) {
        String digits = raw.replaceAll("[^0-9]", "");
        return digits.isEmpty() ? 0 : Double.parseDouble(digits);
    }

    private static double round(double value) {
        return Math.round(value * 100) / 100.0;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record Auction(double price, String seller, int amount) {
    }

    private record Order(String name, double price, String buyer) {
    }
}
