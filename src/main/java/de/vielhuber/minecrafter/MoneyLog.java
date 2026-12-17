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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps the server transaction log so sales can be counted exactly.
 *
 * The server prints the log as chat pages. Every page shifts while new
 * transactions arrive, so entries are counted per page and merged by
 * multiplicity instead of by position.
 */
public final class MoneyLog {
    private static final Logger log = LoggerFactory.getLogger(MoneyLog.class);
    private static final Pattern ENTRY =
            Pattern.compile("\\[(\\d{2})\\.(\\d{2})\\.(\\d{2})\\] \\((\\d{2}):(\\d{2})\\) (.+?) - \\$([0-9.]+)");
    private static final Pattern HEADER =
            Pattern.compile("Deine Transaktionen \\(Seite (\\d+)/(\\d+)\\)");
    private static final String SALE_PREFIX = "Auktionshaus »";
    private static final String PURCHASE_PREFIX = "Auktionshaus «";
    private static final String TAX_PREFIX = "Steuern «";
    private static final Path STATE = Path.of("run", "moneylog.json");
    private static final long POLL_MILLIS = 120_000L;
    private static final int MAX_PAGES = 80;
    private static final int MAX_ENTRIES = 20_000;

    private final MenuSession menu;
    private final Object bufferLock = new Object();
    private final List<String> pageBuffer = new ArrayList<>();
    private final Map<String, Integer> known = new HashMap<>();
    private final List<Entry> entries = new ArrayList<>();

    private volatile boolean running = true;
    private volatile int totalPages = 1;
    private volatile int expectedPage = -1;
    private volatile boolean pageSeen;
    private volatile boolean backfilled;
    private long lastPoll;
    private Thread worker;

    public MoneyLog(MenuSession menu) {
        this.menu = menu;
        load();
    }

    /**
     * One server transaction with its direction and amount.
     */
    public record Entry(LocalDateTime at, String kind, String partner, long amount) {
    }

    public void start() {
        worker = new Thread(this::loop, "moneylog");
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
     * True for the lines the server prints for the transaction log.
     */
    public static boolean isLogLine(String text) {
        return text.startsWith("Deine Transaktionen (Seite") || ENTRY.matcher(text).matches();
    }

    /**
     * Collect a chat line of the transaction log.
     */
    public void record(String text) {
        Matcher header = HEADER.matcher(text);
        if (header.find() && Integer.parseInt(header.group(1)) == expectedPage) {
            pageSeen = true;
        }
        synchronized (bufferLock) {
            pageBuffer.add(text);
        }
    }

    /**
     * Auction payouts grouped by weekday and part of the day, Monday first.
     */
    public JsonArray salesGrid() {
        long[][] counts = new long[7][4];
        long[][] revenue = new long[7][4];
        synchronized (entries) {
            for (Entry entry : entries) {
                if (!entry.kind().equals("sale")) {
                    continue;
                }
                int day = entry.at().getDayOfWeek().getValue() - 1;
                int part = entry.at().getHour() / 6;
                counts[day][part]++;
                revenue[day][part] += entry.amount();
            }
        }
        JsonArray grid = new JsonArray();
        for (int day = 0; day < 7; day++) {
            for (int part = 0; part < 4; part++) {
                JsonObject cell = new JsonObject();
                cell.addProperty("day", day);
                cell.addProperty("part", part);
                cell.addProperty("count", counts[day][part]);
                cell.addProperty("revenue", revenue[day][part]);
                grid.add(cell);
            }
        }
        return grid;
    }

    /**
     * Number of recorded auction payouts.
     */
    public int saleCount() {
        int count = 0;
        synchronized (entries) {
            for (Entry entry : entries) {
                if (entry.kind().equals("sale")) {
                    count++;
                }
            }
        }
        return count;
    }

    private void loop() {
        while (running) {
            try {
                if (!backfilled) {
                    if (fetch(1) < 0) {
                        sleep(5_000);
                        continue;
                    }
                    if (totalPages <= 1 && entryCount() == 0) {
                        sleep(10_000);
                        continue;
                    }
                    for (int page = 2; page <= Math.min(MAX_PAGES, totalPages); page++) {
                        fetch(page);
                    }
                    for (int page = 1; page <= Math.min(MAX_PAGES, totalPages); page++) {
                        fetch(page);
                    }
                    backfilled = true;
                    lastPoll = System.currentTimeMillis();
                    log.info("Transaktions-Log gelesen: {} Einträge.", entryCount());
                    save();
                    continue;
                }
                if (System.currentTimeMillis() - lastPoll < POLL_MILLIS) {
                    sleep(5_000);
                    continue;
                }
                lastPoll = System.currentTimeMillis();
                int added = 0;
                for (int page = 1; page <= Math.min(3, totalPages); page++) {
                    int fresh = fetch(page);
                    if (fresh <= 0) {
                        break;
                    }
                    added += fresh;
                }
                if (added > 0) {
                    log.info("Transaktions-Log: {} neue Einträge.", added);
                    save();
                }
            } catch (RuntimeException e) {
                log.warn("Transaktions-Log-Fehler: {}", e.toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Request one page and merge what the server printed. Returns the number of
     * new entries, or -1 while the bot is not connected.
     */
    private int fetch(int page) throws InterruptedException {
        menu.lock();
        try {
            mergePage();
            menu.clear();
            pageSeen = false;
            expectedPage = page;
            if (!menu.command("money log " + page)) {
                expectedPage = -1;
                return -1;
            }
            long deadline = System.currentTimeMillis() + 8_000;
            while (!pageSeen && System.currentTimeMillis() < deadline) {
                sleep(100);
            }
            sleep(200);
        } finally {
            menu.unlock();
        }
        expectedPage = -1;
        return mergePage();
    }

    private int mergePage() {
        List<String> lines;
        synchronized (bufferLock) {
            lines = new ArrayList<>(pageBuffer);
            pageBuffer.clear();
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Entry> parsed = new LinkedHashMap<>();
        for (String line : lines) {
            Matcher header = HEADER.matcher(line);
            if (header.find()) {
                totalPages = Math.max(1, Integer.parseInt(header.group(2)));
                continue;
            }
            Matcher match = ENTRY.matcher(line);
            if (!match.matches()) {
                continue;
            }
            Entry entry = parse(match);
            String key = keyOf(entry);
            counts.merge(key, 1, Integer::sum);
            parsed.put(key, entry);
        }
        int added = 0;
        synchronized (entries) {
            for (Map.Entry<String, Integer> page : counts.entrySet()) {
                String key = page.getKey();
                int seen = known.getOrDefault(key, 0);
                for (int i = seen; i < page.getValue(); i++) {
                    entries.add(parsed.get(key));
                    added++;
                }
                known.put(key, Math.max(seen, page.getValue()));
            }
            entries.sort(Comparator.comparing(Entry::at).reversed());
            while (entries.size() > MAX_ENTRIES) {
                entries.remove(entries.size() - 1);
            }
        }
        return added;
    }

    private static String keyOf(Entry entry) {
        return entry.at() + "|" + entry.kind() + "|" + entry.partner() + "|" + entry.amount();
    }

    private static Entry parse(Matcher match) {
        int day = Integer.parseInt(match.group(1));
        int month = Integer.parseInt(match.group(2));
        int year = 2000 + Integer.parseInt(match.group(3));
        int hour = Integer.parseInt(match.group(4));
        int minute = Integer.parseInt(match.group(5));
        String label = match.group(6).strip();
        long amount = Long.parseLong(match.group(7).replace(".", ""));
        String kind = "other";
        String partner = label;
        if (label.startsWith(SALE_PREFIX)) {
            kind = "sale";
            partner = label.substring(SALE_PREFIX.length()).strip();
        } else if (label.startsWith(PURCHASE_PREFIX)) {
            kind = "purchase";
            partner = label.substring(PURCHASE_PREFIX.length()).strip();
        } else if (label.startsWith(TAX_PREFIX)) {
            kind = "tax";
            partner = label.substring(TAX_PREFIX.length()).strip();
        }
        return new Entry(LocalDateTime.of(year, month, day, hour, minute), kind, partner, amount);
    }

    private int entryCount() {
        synchronized (entries) {
            return entries.size();
        }
    }

    private static void sleep(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    private void load() {
        if (!Files.isRegularFile(STATE)) {
            return;
        }
        try {
            JsonElement root = JsonParser.parseString(Files.readString(STATE));
            if (!root.isJsonObject()) {
                return;
            }
            JsonObject json = root.getAsJsonObject();
            if (!json.has("entries") || !json.get("entries").isJsonArray()) {
                return;
            }
            for (JsonElement element : json.getAsJsonArray("entries")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject item = element.getAsJsonObject();
                try {
                    Entry entry = new Entry(
                            LocalDateTime.parse(item.get("at").getAsString()),
                            item.get("kind").getAsString(),
                            item.get("partner").getAsString(),
                            item.get("amount").getAsLong());
                    entries.add(entry);
                    known.merge(keyOf(entry), 1, Integer::sum);
                } catch (RuntimeException e) {
                    log.debug("Transaktion übersprungen: {}", e.toString());
                }
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Transaktions-Log konnte nicht geladen werden: {}", e.toString());
        }
        backfilled = !entries.isEmpty();
    }

    private void save() {
        JsonArray array = new JsonArray();
        synchronized (entries) {
            for (Entry entry : entries) {
                JsonObject item = new JsonObject();
                item.addProperty("at", entry.at().toString());
                item.addProperty("kind", entry.kind());
                item.addProperty("partner", entry.partner());
                item.addProperty("amount", entry.amount());
                array.add(item);
            }
        }
        JsonObject json = new JsonObject();
        json.addProperty("saved_at", LocalDateTime.now().withNano(0).toString());
        json.add("entries", array);
        try {
            Path temporary = STATE.resolveSibling("moneylog.json.tmp");
            Files.writeString(temporary, json.toString(), StandardCharsets.UTF_8);
            Files.move(temporary, STATE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Transaktions-Log konnte nicht gespeichert werden: {}", e.toString());
        }
    }
}
