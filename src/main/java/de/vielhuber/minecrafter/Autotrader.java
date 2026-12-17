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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.text.NumberFormat;
import java.util.Locale;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Buys cheap auction stacks and lists them just below the next price level.
 *
 * Every decision is bound to the current balance and the latest market feed, so
 * the trader only spends money the account actually has.
 */
public final class Autotrader {
    private static final Logger log = LoggerFactory.getLogger(Autotrader.class);
    private static final Path STATE = Path.of("run", "autotrader.json");
    private static final long FEED_MAX_AGE_SECONDS = 1800;
    private static final long ITEM_MAX_AGE_SECONDS = 3600;
    private static final long ITEM_COOLDOWN_MILLIS = 30 * 60_000L;
    private static final int MAX_TRADES = 20;
    private static final int MAX_LISTINGS = 200;

    private final Config config;
    private final BotMonitor monitor;
    private final TradingService trading;
    private final Supplier<Bot> bot;
    private final Reporter reporter;
    private final Path feedPath;
    private final Map<Integer, Long> cooldown = new ConcurrentHashMap<>();
    private final Map<Integer, Long> inventorySince = new ConcurrentHashMap<>();
    private final Deque<JsonObject> trades = new ArrayDeque<>();
    private final Deque<JsonObject> listings = new ArrayDeque<>();
    private final Deque<JsonObject> sales = new ArrayDeque<>();

    private volatile boolean running = true;
    private volatile boolean enabled;
    private volatile long nextCheck;
    private long lastBalance;
    private long lastSaleCheck;
    private long lastRelistCheck;
    private long lastCollectCheck;
    private long lastValveCheck;
    private long lastListingCheck;
    private long otherIncome;
    private volatile String message = "Autotrader ist aus.";
    private volatile String lastAction = "";
    private volatile String lastActionAt = "";
    private Thread worker;

    /**
     * Bag goods that qualify for the buy-order valve, best price ratio first.
     */
    private record ValveCandidate(int itemId, String name, String term, double floor, double ratio) {
    }

    public Autotrader(Config config, BotMonitor monitor, TradingService trading, Supplier<Bot> bot,
                      Reporter reporter) {
        this.config = config;
        this.monitor = monitor;
        this.trading = trading;
        this.bot = bot;
        this.reporter = reporter;
        this.feedPath = Path.of(config.market.snapshot);
        this.enabled = config.trader.enabled;
        load();
    }

    public void start() {
        worker = new Thread(this::loop, "autotrader");
        worker.setDaemon(true);
        worker.start();
    }

    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
        }
    }

    public synchronized void setEnabled(boolean value) {
        enabled = value;
        message = value ? "Ich suche ein Geschäft, das zu deinem Geld passt." : "Autotrader ist aus.";
        nextCheck = 0;
        save();
    }

    public JsonObject state() {
        JsonObject json = new JsonObject();
        json.addProperty("enabled", enabled);
        json.addProperty("message", message);
        String action = lastAction;
        String actionAt = lastActionAt;
        if (action.isBlank()) {
            synchronized (trades) {
                JsonObject last = trades.peekFirst();
                if (last != null) {
                    action = text(last, "item") + ": " + (int) number(last, "amount") + " Stück für "
                            + money(number(last, "cost")) + " gekauft und für "
                            + money(number(last, "price")) + " eingestellt.";
                    actionAt = text(last, "at");
                }
            }
        }
        json.addProperty("last_action", action);
        json.addProperty("last_action_at", actionAt);
        json.addProperty("next_check", nextCheck > 0
                ? LocalDateTime.ofInstant(Instant.ofEpochMilli(nextCheck), ZoneId.systemDefault())
                .withNano(0).toString()
                : "");
        json.addProperty("interval_seconds", config.trader.interval_seconds);
        JsonArray list = new JsonArray();
        synchronized (trades) {
            for (JsonObject trade : trades) {
                list.add(trade);
            }
        }
        json.add("trades", list);
        json.add("sales", salesArray());
        long realizedTotal = 0;
        long realizedToday = 0;
        String today = LocalDate.now().toString();
        synchronized (sales) {
            for (JsonObject sale : sales) {
                long profit = Math.round(number(sale, "profit"));
                realizedTotal += profit;
                if (text(sale, "at").startsWith(today)) {
                    realizedToday += profit;
                }
            }
        }
        long openCost = 0;
        long openProfit = 0;
        synchronized (listings) {
            for (JsonObject listing : listings) {
                long price = Math.round(number(listing, "price"));
                long cost = Math.round(number(listing, "cost"));
                openCost += cost;
                openProfit += Math.round(price * (1 - tax(price))) - cost;
            }
        }
        json.addProperty("sold_count", sales.size());
        json.addProperty("realized_total", realizedTotal);
        json.addProperty("realized_today", realizedToday);
        JsonArray listingArray = new JsonArray();
        synchronized (listings) {
            for (JsonObject listing : listings) {
                JsonObject entry = listing.deepCopy();
                String at = text(listing, "at");
                try {
                    LocalDateTime created = LocalDateTime.parse(at);
                    entry.addProperty("expires_at", created.plusHours(24).withNano(0).toString());
                } catch (DateTimeParseException e) {
                    entry.addProperty("expires_at", "");
                }
                listingArray.add(entry);
            }
        }
        json.add("listings", listingArray);
        json.addProperty("open_count", listings.size());
        json.addProperty("open_cost", openCost);
        json.addProperty("other_income", otherIncome);
        json.addProperty("book_profit", openProfit);
        return json;
    }

    /**
     * Collect the realized sales as a copy for the dashboard.
     */
    private JsonArray salesArray() {
        JsonArray array = new JsonArray();
        synchronized (sales) {
            for (JsonObject sale : sales) {
                array.add(sale);
            }
        }
        return array;
    }

    private void loop() {
        while (running) {
            try {
                watchSales();
                syncListings();
                trackInventoryAge();
                freeSpaceWithOrders();
                collectReturned();
                relistExpired();
                tick();
            } catch (RuntimeException e) {
                log.warn("Autotrader-Fehler: {}", e.toString());
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Detect sold listings by matching a balance increase against open listings.
     */
    private void watchSales() {
        long now = System.currentTimeMillis();
        if (now - lastSaleCheck < 3000) {
            return;
        }
        lastSaleCheck = now;
        long balance = monitor.balanceValue();
        if (balance <= 0) {
            return;
        }
        if (lastBalance <= 0) {
            lastBalance = balance;
            return;
        }
        long delta = balance - lastBalance;
        lastBalance = balance;
        if (delta <= 0) {
            return;
        }
        List<JsonObject> open;
        synchronized (listings) {
            open = new ArrayList<>(listings);
        }
        List<JsonObject> sold = matchSales(open, delta);
        if (sold.isEmpty()) {
            otherIncome += delta;
            log.info("Autotrader: {} ohne Angebot eingegangen.", money(delta));
            save();
            return;
        }
        for (JsonObject match : sold) {
            synchronized (listings) {
                listings.remove(match);
            }
            long cost = Math.round(number(match, "cost"));
            String item = text(match, "item");
            long revenue = Math.round(number(match, "price")
                    * (1 - tax(number(match, "price"))));
            JsonObject sale = new JsonObject();
            sale.addProperty("at", LocalDateTime.now().withNano(0).toString());
            sale.addProperty("item", item);
            sale.addProperty("amount", (int) number(match, "amount"));
            sale.addProperty("cost", cost);
            sale.addProperty("revenue", revenue);
            sale.addProperty("profit", revenue - cost);
            synchronized (sales) {
                sales.addFirst(sale);
                while (sales.size() > MAX_TRADES) {
                    sales.removeLast();
                }
            }
            lastAction = item + ": für " + money(revenue) + " verkauft, "
                    + money(revenue - cost) + " Gewinn.";
            lastActionAt = LocalDateTime.now().withNano(0).toString();
            log.info("Autotrader: {}.", lastAction);
            reporter.trade("Verkauft: " + item + " für " + money(revenue) + ", Gewinn "
                    + money(revenue - cost) + ".");
        }
        save();
    }

    /**
     * Find the open listings that explain a balance increase.
     *
     * Picks a single exact match first, then grows a greedy sum of listings so
     * several sales inside one polling window still land in the right place.
     */
    private static List<JsonObject> matchSales(List<JsonObject> open, long delta) {
        long tolerance = Math.max(5, Math.round(delta * 0.03));
        for (JsonObject listing : open) {
            long expected = expectedRevenue(listing);
            if (Math.abs(delta - expected) <= tolerance) {
                return List.of(listing);
            }
        }
        List<JsonObject> pool = new ArrayList<>(open);
        pool.sort((left, right) -> Long.compare(expectedRevenue(right), expectedRevenue(left)));
        List<JsonObject> picked = new ArrayList<>();
        long remaining = delta;
        while (remaining > tolerance) {
            JsonObject next = null;
            for (JsonObject listing : pool) {
                if (expectedRevenue(listing) <= remaining + tolerance) {
                    next = listing;
                    break;
                }
            }
            if (next == null) {
                break;
            }
            picked.add(next);
            pool.remove(next);
            remaining -= expectedRevenue(next);
        }
        if (!picked.isEmpty() && Math.abs(remaining) <= tolerance) {
            return picked;
        }
        return List.of();
    }

    private static long expectedRevenue(JsonObject listing) {
        long price = Math.round(number(listing, "price"));
        return Math.round(price * (1 - tax(price)));
    }

    /**
     * Relist returned goods from expired auctions at a price the market pays.
     */
    private void relistExpired() {
        if (!enabled) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastRelistCheck < 60_000) {
            return;
        }
        lastRelistCheck = now;
        JsonObject feed = readFeed();
        if (feed == null) {
            return;
        }
        List<JsonObject> expired = new ArrayList<>();
        synchronized (listings) {
            for (JsonObject listing : listings) {
                String expires = text(listing, "at");
                try {
                    LocalDateTime at = LocalDateTime.parse(expires);
                    if (at.plusHours(24).isBefore(LocalDateTime.now())) {
                        expired.add(listing);
                    }
                } catch (DateTimeParseException e) {
                    // keep entries without a timestamp
                }
            }
        }
        for (JsonObject listing : expired) {
            int itemId = (int) number(listing, "item_id");
            String name = text(listing, "item");
            JsonObject item = findItem(feed, itemId, name);
            if (itemId <= 0 && item != null) {
                itemId = itemId(item);
            }
            int amount = (int) number(listing, "amount");
            if (itemId <= 0 || amount <= 0) {
                removeListing(listing);
                continue;
            }
            int have = monitor.inventoryAmount(itemId);
            if (have < amount) {
                boolean giveUp = listingAgeHours(listing) > 26;
                if (giveUp) {
                    removeListing(listing);
                    log.info("Angebot {} abgelaufen, Ware bleibt verschwunden.", name);
                }
                continue;
            }
            double unit = listPrice(item);
            double oldUnit = number(listing, "price") / amount;
            if (oldUnit > 0 && oldUnit < unit) {
                unit = oldUnit;
            }
            if (unit <= 0) {
                removeListing(listing);
                continue;
            }
            long price = Math.max(1, Math.round(unit * amount));
            log.info("Angebot {} abgelaufen, stelle {} Stück für {} erneut ein.",
                    name, amount, money(price));
            message = "Ich stelle " + name + " nach Ablauf für " + money(price) + " neu ein …";
            JsonObject result = trading.sell(itemId, amount, price);
            if (!isOk(result)) {
                message = name + " konnte nicht neu eingestellt werden: " + error(result);
                removeListing(listing);
                continue;
            }
            removeListing(listing);
            JsonObject fresh = new JsonObject();
            fresh.addProperty("at", LocalDateTime.now().withNano(0).toString());
            fresh.addProperty("item", name);
            fresh.addProperty("item_id", itemId);
            fresh.addProperty("amount", amount);
            fresh.addProperty("cost", Math.round(number(listing, "cost")));
            fresh.addProperty("price", price);
            synchronized (listings) {
                listings.addFirst(fresh);
            }
            lastAction = name + ": nach Ablauf für " + money(price) + " neu eingestellt.";
            lastActionAt = LocalDateTime.now().withNano(0).toString();
            reporter.trade("Neu eingestellt: " + name + ", " + amount + " Stück für "
                    + money(price) + ".");
            save();
        }
    }

    private static long listingAgeHours(JsonObject listing) {
        try {
            LocalDateTime at = LocalDateTime.parse(text(listing, "at"));
            return Duration.between(at, LocalDateTime.now()).toHours();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * Unit price that matches real demand: just below the cheapest offer, else just above the order.
     */
    private static double listPrice(JsonObject item) {
        if (item == null) {
            return 0;
        }
        double order = number(item, "order_price");
        double ask = number(item, "ah_price");
        double unit;
        if (ask > 0) {
            unit = ask * 0.98;
        } else if (order > 0) {
            unit = order * 1.05;
        } else {
            return 0;
        }
        return unit >= 1 ? unit : 0;
    }

    private static JsonObject findItem(JsonObject feed, int itemId, String name) {
        for (JsonElement element : feed.getAsJsonArray("items")) {
            JsonObject item = element.getAsJsonObject();
            if (itemId(item) == itemId) {
                return item;
            }
            if (!name.isBlank() && name.equalsIgnoreCase(text(item, "name"))) {
                return item;
            }
        }
        return null;
    }

    private void removeListing(JsonObject listing) {
        synchronized (listings) {
            listings.remove(listing);
        }
    }

    private double tiedCost() {
        double total = 0;
        synchronized (listings) {
            for (JsonObject listing : listings) {
                total += number(listing, "cost");
            }
        }
        return total;
    }

    /**
     * Drop listings that no longer exist in the auction house.
     *
     * A sale can miss the balance matching, and an expired auction disappears
     * without a matching entry, so the running auctions are the truth.
     */
    private void syncListings() {
        if (!enabled || bot.get() == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastListingCheck < 600_000) {
            return;
        }
        synchronized (listings) {
            if (listings.isEmpty()) {
                return;
            }
        }
        JsonObject result = trading.ownAuctions();
        if (!isOk(result) || !result.has("items")) {
            lastListingCheck = now - 540_000;
            return;
        }
        lastListingCheck = now;
        java.util.Set<String> live = new java.util.HashSet<>();
        for (JsonElement element : result.getAsJsonArray("items")) {
            JsonObject item = element.getAsJsonObject();
            live.add((int) number(item, "item_id") + "|" + (int) number(item, "amount")
                    + "|" + Math.round(number(item, "price")));
        }
        boolean changed = false;
        synchronized (listings) {
            java.util.Iterator<JsonObject> iterator = listings.iterator();
            while (iterator.hasNext()) {
                JsonObject listing = iterator.next();
                String key = (int) number(listing, "item_id") + "|" + (int) number(listing, "amount")
                        + "|" + Math.round(number(listing, "price"));
                if (!live.contains(key)) {
                    iterator.remove();
                    changed = true;
                }
            }
        }
        if (changed) {
            log.info("Autotrader: Angebotsliste mit dem Auktionshaus abgeglichen.");
            save();
        }
    }

    /**
     * Sell bag goods to buy orders when space runs low or a stack was lying around too long.
     *
     * Only items whose best order pays at least 70 % of the auction price are handed
     * over, so the valve frees space without dumping goods. An order the menu does not
     * confirm at that price is skipped and the next candidate is tried.
     */
    private void freeSpaceWithOrders() {
        if (!enabled || bot.get() == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastValveCheck < 120_000) {
            return;
        }
        boolean lowSpace = monitor.freeSlots() < 5;
        long maxAge = Math.round(config.trader.order_fallback_hours * 3_600_000);
        JsonObject feed = readFeed();
        if (feed == null || feedAgeSeconds(feed) > FEED_MAX_AGE_SECONDS) {
            return;
        }
        List<ValveCandidate> candidates = new ArrayList<>();
        for (int itemId : monitor.inventoryItemIds()) {
            if (!lowSpace && now - inventorySince.getOrDefault(itemId, now) < maxAge) {
                continue;
            }
            if (cooldown.getOrDefault(itemId, 0L) > now) {
                continue;
            }
            JsonObject item = findItem(feed, itemId, "");
            if (item == null) {
                continue;
            }
            double amount = number(item, "ah_amount");
            double auction = number(item, "ah_price");
            double order = number(item, "order_price");
            if (amount <= 0 || auction <= 0 || order <= 0) {
                continue;
            }
            double unit = auction / amount;
            double floor = unit * 0.7;
            if (floor <= 0 || order < floor) {
                continue;
            }
            String name = text(item, "name");
            String term = text(item, "term");
            candidates.add(new ValveCandidate(itemId, name, term.isBlank() ? name : term, floor, order / unit));
        }
        if (candidates.isEmpty()) {
            return;
        }
        lastValveCheck = now;
        candidates.sort((left, right) -> Double.compare(right.ratio(), left.ratio()));
        for (ValveCandidate candidate : candidates.subList(0, Math.min(3, candidates.size()))) {
            JsonObject result = trading.deliverToOrder(candidate.term(), candidate.itemId(), candidate.floor());
            if (!isOk(result)) {
                // a stale feed price must not hide the other candidates
                log.info("Order-Ventil: {} nicht lieferbar ({}).", candidate.name(), error(result));
                cooldown.put(candidate.itemId(), now + 3 * 60_000L);
                continue;
            }
            long price = Math.round(number(result, "price"));
            int sold = (int) number(result, "sold");
            message = candidate.name() + ": " + sold + " Stück für je " + money(price)
                    + " an eine Order verkauft.";
            lastAction = message;
            lastActionAt = LocalDateTime.now().withNano(0).toString();
            log.info("Autotrader: {}.", message);
            reporter.trade("Verkauft an Order: " + candidate.name() + ", " + sold + " Stück für je "
                    + money(price) + ".");
            inventorySince.remove(candidate.itemId());
            save();
            return;
        }
    }

    /**
     * Remember since when each item id is lying in the bag.
     */
    private void trackInventoryAge() {
        long now = System.currentTimeMillis();
        List<Integer> present = monitor.inventoryItemIds();
        boolean changed = false;
        for (int itemId : present) {
            if (inventorySince.putIfAbsent(itemId, now) == null) {
                changed = true;
            }
        }
        for (Integer itemId : new ArrayList<>(inventorySince.keySet())) {
            if (!present.contains(itemId)) {
                inventorySince.remove(itemId);
                changed = true;
            }
        }
        if (changed) {
            save();
        }
    }

    /**
     * Collect returned goods from expired auctions while the inventory has room.
     */
    private void collectReturned() {
        if (!enabled) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastCollectCheck < 120_000) {
            return;
        }
        if (monitor.freeSlots() <= 0) {
            return;
        }
        lastCollectCheck = now;
        JsonObject result = trading.collectExpired();
        int collected = result.has("collected") ? result.get("collected").getAsInt() : 0;
        if (collected <= 0) {
            return;
        }
        message = result.get("message").getAsString();
        lastAction = message;
        lastActionAt = LocalDateTime.now().withNano(0).toString();
        reporter.trade("Abholung: " + collected + " abgelaufene Angebote.");
        log.info("Autotrader: {}.", message);
        save();
    }

    private void tick() {
        if (!enabled || System.currentTimeMillis() < nextCheck) {
            return;
        }
        nextCheck = System.currentTimeMillis() + Math.max(1, config.trader.interval_seconds) * 1000L;
        decide();
        save();
    }

    private void decide() {
        if (!config.market.enabled) {
            retryIn(60, "Der Marktleser ist aus. Ich kann keine Preise sehen.");
            return;
        }
        Bot current = bot.get();
        if (current == null) {
            retryIn(15, "Ich verbinde mich gerade …");
            return;
        }
        Long refreshed = current.refreshBalance();
        long balance = refreshed != null ? refreshed : monitor.balanceValue();
        if (balance <= 0) {
            retryIn(15, "Ich lese gerade deinen Kontostand …");
            return;
        }

        JsonObject feed = readFeed();
        if (feed == null) {
            retryIn(30, "Ich habe noch keine Marktpreise.");
            return;
        }
        if (feedAgeSeconds(feed) > FEED_MAX_AGE_SECONDS) {
            retryIn(60, "Die Preise sind zu alt. Ich warte auf den nächsten Markt-Lauf.");
            return;
        }

        if (monitor.freeSlots() < 2) {
            retryIn(120, "Mein Rucksack ist voll. Ich kaufe nichts nach.");
            return;
        }

        double budget = balance - config.trader.reserve;
        double cap = balance * config.trader.max_cost_share;
        double wealth = balance + tiedCost();
        double share = wealth * config.trader.max_trade_share;
        double limit = Math.min(budget, Math.min(cap, Math.min(config.trader.max_trade, share)));
        if (limit <= 0) {
            retryIn(120, "Dein Geld ist reserviert. Ich warte.");
            return;
        }

        Candidate best = null;
        Candidate blocked = null;
        for (JsonElement element : feed.getAsJsonArray("items")) {
            JsonObject item = element.getAsJsonObject();
            Candidate candidate = candidate(item);
            if (candidate == null) {
                continue;
            }
            if (cooldown.getOrDefault(candidate.itemId, 0L) > System.currentTimeMillis()) {
                continue;
            }
            if (!candidate.seller.isBlank() && candidate.seller.equalsIgnoreCase(monitor.usernameValue())) {
                continue;
            }
            if (candidate.cost > limit) {
                if (blocked == null || candidate.cost < blocked.cost) {
                    blocked = candidate;
                }
                continue;
            }
            if (best == null || candidate.net / candidate.cost > best.net / best.cost) {
                best = candidate;
            }
        }

        if (best == null) {
            if (blocked != null && blocked.cost > balance) {
                message = "Die guten Geschäfte sind zu teuer. " + blocked.name + " kostet "
                        + money(blocked.cost) + ", du hast " + money(balance) + ".";
            } else if (blocked != null) {
                message = "Ich halte Geld zurück. " + blocked.name + " kostet " + money(blocked.cost)
                        + ", pro Kauf nehme ich höchstens " + money(limit) + ".";
            } else {
                message = "Gerade gibt es kein Geschäft, das sich lohnt. Ich schaue weiter.";
            }
            return;
        }

        message = "Ich kaufe " + best.name + " für " + money(best.cost) + " …";
        JsonObject buy = trading.buy(best.term, best.itemId, false);
        if (!isOk(buy)) {
            message = "Der Kauf hat nicht geklappt: " + error(buy);
            cooldown.put(best.itemId, System.currentTimeMillis() + 5 * 60_000L);
            return;
        }
        int bought = buy.has("amount") ? buy.get("amount").getAsInt() : best.amount;
        long price = Math.max(Math.round(best.targetUnit * bought), Math.round(best.cost * 1.1));

        message = "Ich stelle " + best.name + " für " + money(price) + " wieder ein …";
        JsonObject sell = trading.sell(best.itemId, bought, price);
        if (!isOk(sell)) {
            message = best.name + " ist gekauft, aber das Einstellen hat nicht geklappt: " + error(sell);
            lastAction = best.name + " für " + money(best.cost) + " gekauft";
            lastActionAt = LocalDateTime.now().withNano(0).toString();
            cooldown.put(best.itemId, System.currentTimeMillis() + ITEM_COOLDOWN_MILLIS);
            return;
        }

        lastAction = best.name + ": " + bought + " Stück für " + money(best.cost)
                + " gekauft und für " + money(price) + " eingestellt.";
        lastActionAt = LocalDateTime.now().withNano(0).toString();
        message = "Fertig. Ich suche das nächste Geschäft.";
        cooldown.put(best.itemId, System.currentTimeMillis() + ITEM_COOLDOWN_MILLIS);
        record(best, bought, price);
        reporter.trade("Gekauft: " + best.name + ", " + bought + " Stück für " + money(best.cost)
                + ". Steht jetzt für " + money(price) + " im Verkauf.");
        current.refreshBalance();
        log.info("Autotrader: {}.", lastAction);
    }

    /**
     * Build a resale candidate from one feed entry, or null when it is not worth a trade.
     */
    private Candidate candidate(JsonObject item) {
        int itemId = itemId(item);
        String term = text(item, "term");
        String name = text(item, "name");
        double ahPrice = number(item, "ah_price");
        int amount = (int) number(item, "ah_amount");
        if (itemId <= 0 || ahPrice <= 0 || amount <= 0) {
            return null;
        }
        long updated = timestamp(text(item, "updated_at"));
        if (updated <= 0 || System.currentTimeMillis() - updated > ITEM_MAX_AGE_SECONDS * 1000L) {
            return null;
        }
        if (term.isBlank()) {
            term = name;
        }
        if (term.isBlank()) {
            return null;
        }
        String seller = text(item, "ah_seller");
        double cost = ahPrice * amount;
        double orderPrice = number(item, "order_price");
        // a buy order far below the cheapest offer means the market has no real demand
        if (orderPrice > 0 && orderPrice < ahPrice * 0.5) {
            return null;
        }
        double nextPrice = number(item, "ah_next_price");
        double median = number(item, "median_7d");
        // only the next real offer counts, a high median is no demand
        if (nextPrice <= ahPrice * 1.15) {
            return null;
        }
        double target = nextPrice * 0.99;
        if (median > 0 && target > median * 1.5) {
            target = median * 1.2;
        }
        double price = Math.rint(target * amount);
        if (price <= cost * 1.05) {
            return null;
        }
        double net = price * (1 - tax(price)) - cost - Math.ceil(price * 0.01);
        double margin = net / cost;
        if (margin < config.trader.min_margin) {
            return null;
        }
        return new Candidate(itemId, term, name.isBlank() ? term : name, amount, cost, target, net, seller);
    }

    private void retryIn(long seconds, String text) {
        message = text;
        nextCheck = System.currentTimeMillis() + seconds * 1000L;
    }

    private JsonObject readFeed() {
        if (!Files.isRegularFile(feedPath)) {
            return null;
        }
        try {
            JsonElement root = JsonParser.parseString(Files.readString(feedPath));
            if (!root.isJsonObject() || !root.getAsJsonObject().has("items")) {
                return null;
            }
            return root.getAsJsonObject();
        } catch (IOException | RuntimeException e) {
            log.warn("Autotrader konnte die Marktdaten nicht lesen: {}", e.toString());
            return null;
        }
    }

    private long feedAgeSeconds(JsonObject feed) {
        String generated = text(feed, "generated_at");
        try {
            LocalDateTime at = LocalDateTime.parse(generated);
            return Math.max(0, Duration.between(at, LocalDateTime.now()).toSeconds());
        } catch (DateTimeParseException e) {
            return FEED_MAX_AGE_SECONDS + 1;
        }
    }

    private void record(Candidate candidate, int bought, long price) {
        JsonObject trade = new JsonObject();
        trade.addProperty("at", LocalDateTime.now().withNano(0).toString());
        trade.addProperty("item", candidate.name);
        trade.addProperty("amount", bought);
        trade.addProperty("cost", Math.round(candidate.cost));
        trade.addProperty("price", price);
        trade.addProperty("net", Math.round(candidate.net));
        synchronized (trades) {
            trades.addFirst(trade);
            while (trades.size() > MAX_TRADES) {
                trades.removeLast();
            }
        }
        JsonObject listing = new JsonObject();
        listing.addProperty("at", text(trade, "at"));
        listing.addProperty("item", candidate.name);
        listing.addProperty("item_id", candidate.itemId);
        listing.addProperty("amount", bought);
        listing.addProperty("cost", Math.round(candidate.cost));
        listing.addProperty("price", price);
        synchronized (listings) {
            listings.addFirst(listing);
            while (listings.size() > MAX_LISTINGS) {
                listings.removeLast();
            }
        }
    }

    private void load() {
        if (!Files.isRegularFile(STATE)) {
            return;
        }
        try {
            JsonObject json = JsonParser.parseString(Files.readString(STATE)).getAsJsonObject();
            enabled = json.has("enabled") && json.get("enabled").getAsBoolean();
            lastAction = json.has("last_action") ? json.get("last_action").getAsString() : "";
            lastActionAt = json.has("last_action_at") ? json.get("last_action_at").getAsString() : "";
            if (json.has("trades") && json.get("trades").isJsonArray()) {
                for (JsonElement element : json.getAsJsonArray("trades")) {
                    if (element.isJsonObject()) {
                        trades.addLast(element.getAsJsonObject());
                    }
                }
            }
            otherIncome = json.has("other_income")
                    ? Math.round(json.get("other_income").getAsDouble()) : 0;
            if (json.has("listings") && json.get("listings").isJsonArray()) {
                for (JsonElement element : json.getAsJsonArray("listings")) {
                    if (element.isJsonObject()) {
                        listings.addLast(element.getAsJsonObject());
                    }
                }
            }
            if (json.has("sales") && json.get("sales").isJsonArray()) {
                for (JsonElement element : json.getAsJsonArray("sales")) {
                    if (element.isJsonObject()) {
                        sales.addLast(element.getAsJsonObject());
                    }
                }
            }
            if (json.has("inventory_since") && json.get("inventory_since").isJsonObject()) {
                for (Map.Entry<String, JsonElement> entry : json.getAsJsonObject("inventory_since").entrySet()) {
                    try {
                        inventorySince.put(Integer.parseInt(entry.getKey()), entry.getValue().getAsLong());
                    } catch (NumberFormatException e) {
                        log.debug("Inventaralter ignoriert: {}", entry.getKey());
                    }
                }
            }
            message = enabled ? "Autotrader ist an und sucht ein Geschäft." : "Autotrader ist aus.";
        } catch (IOException | RuntimeException e) {
            log.warn("Autotrader-Zustand konnte nicht geladen werden: {}", e.toString());
        }
    }

    private synchronized void save() {
        JsonObject json = new JsonObject();
        json.addProperty("enabled", enabled);
        json.addProperty("saved_at", LocalDateTime.now().withNano(0).toString());
        json.addProperty("last_action", lastAction);
        json.addProperty("last_action_at", lastActionAt);
        JsonArray list = new JsonArray();
        synchronized (trades) {
            for (JsonObject trade : trades) {
                list.add(trade);
            }
        }
        json.add("trades", list);
        JsonArray openListings = new JsonArray();
        synchronized (listings) {
            for (JsonObject listing : listings) {
                openListings.add(listing);
            }
        }
        json.addProperty("other_income", otherIncome);
        JsonObject since = new JsonObject();
        for (Map.Entry<Integer, Long> entry : inventorySince.entrySet()) {
            since.addProperty(String.valueOf(entry.getKey()), entry.getValue());
        }
        json.add("inventory_since", since);
        json.add("listings", openListings);
        json.add("sales", salesArray());
        try {
            Files.createDirectories(STATE.toAbsolutePath().getParent());
            Path temporary = STATE.resolveSibling(STATE.getFileName() + ".tmp");
            Files.writeString(temporary, json.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, STATE, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(temporary, STATE, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warn("Autotrader-Zustand konnte nicht gespeichert werden: {}", e.toString());
        }
    }

    private static boolean isOk(JsonObject json) {
        return json.has("ok") && json.get("ok").getAsBoolean();
    }

    private static String error(JsonObject json) {
        String error = text(json, "error");
        return error.isBlank() ? "Unbekannter Fehler." : error;
    }

    private static int itemId(JsonObject item) {
        String key = text(item, "item");
        if (key.startsWith("id:")) {
            try {
                return Integer.parseInt(key.substring(3));
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    private static String text(JsonObject json, String key) {
        return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsString() : "";
    }

    private static double number(JsonObject json, String key) {
        try {
            return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsDouble() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static long timestamp(String value) {
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static double tax(double total) {
        if (total <= 10_000) {
            return 0.01;
        }
        if (total <= 1_000_000) {
            return 0.02;
        }
        return 0.03;
    }

    private static String money(double value) {
        return NumberFormat.getIntegerInstance(Locale.GERMANY).format(Math.round(value)) + "\u00A0$";
    }

    private record Candidate(int itemId, String term, String name, int amount, double cost,
                             double targetUnit, double net, String seller) {
    }
}
