package de.vielhuber.minecrafter;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Executes manual buy and sell actions through the game menus.
 *
 * Every action takes the menu lock, verifies what is on screen and reports back
 * exactly what happened. Nothing runs in the background.
 */
public final class TradingService {
    private static final Logger log = LoggerFactory.getLogger(TradingService.class);
    private static final Pattern PRICE = Pattern.compile("(?:Preis|Preis pro Stück):\\s*\\$([0-9.,]+)");
    private static final int PLAYER_AREA_START = 9;
    private static final String[] CONFIRM_WORDS = {"bestätig", "bestatig", "kaufen", "confirm", "kauf"};

    private final MenuSession menu;
    private final BotMonitor monitor;
    private volatile JsonObject lastAction = idle();

    public TradingService(MenuSession menu, BotMonitor monitor) {
        this.menu = menu;
        this.monitor = monitor;
    }

    public JsonObject state() {
        return lastAction;
    }

    /**
     * Buy the cheapest auction stack that matches a search term.
     */
    public JsonObject buy(String term, int itemId, boolean dry) {
        if (term == null || term.isBlank()) {
            return fail("Bitte einen Suchbegriff angeben.");
        }
        try {
            menu.lock();
            try {
                clearWindow();
                Listing cheapest = null;
                MenuSession.Window confirm = null;
                for (int attempt = 0; attempt < 3 && confirm == null; attempt++) {
                    MenuSession.Window window = menu.open("ah " + term);
                    if (window == null) {
                        continue;
                    }
                    window = awaitListings(window);
                    Thread.sleep(1000);
                    window = latest(window);
                    List<Listing> listings = listings(window, itemId);
                    if (listings.isEmpty()) {
                        clearWindow();
                        continue;
                    }
                    listings.sort(Comparator.comparingDouble(listing -> listing.unitPrice));
                    cheapest = listings.get(0);
                    double total = cheapest.amount * cheapest.unitPrice;
                    long balance = monitor.balanceValue();
                    if (balance > 0 && total > balance) {
                        clearWindow();
                        return fail("Dafür reicht dein Geld nicht: Das Angebot kostet " + Math.round(total) + " $.");
                    }
                    log.info("Kaufe {} x {} für {} $/Stück (Versuch {}).",
                            cheapest.amount, term, cheapest.unitPrice, attempt + 1);
                    menu.click(latest(window), cheapest.slot, false);
                    confirm = menu.await(4000);
                    if (confirm == null) {
                        clearWindow();
                    }
                }
                if (cheapest == null) {
                    return fail("Keine passenden Angebote gefunden.");
                }
                if (confirm == null) {
                    return fail("Das Auktionshaus hat nicht reagiert. Bitte nochmal versuchen.");
                }

                JsonObject result = action("Kauf", term, cheapest.amount, cheapest.unitPrice);
                if (dry) {
                    menu.click(latest(confirm), findCancelSlot(confirm), false);
                    menu.await(2000);
                    clearWindow();
                    result.addProperty("ok", true);
                    result.addProperty("dry", true);
                    result.addProperty("message",
                            "Probe: " + cheapest.amount + " Stück für " + Math.round(cheapest.amount * cheapest.unitPrice) + " $.");
                    lastAction = result;
                    return result;
                }
                GuiWindow.Item button = findConfirm(confirm);
                if (button == null) {
                    clearWindow();
                    return fail("Bestätigungsfenster hatte keinen Kaufen-Knopf.");
                }
                menu.click(latest(confirm), button.slot(), false);
                menu.await(4000);
                clearWindow();
                result.addProperty("ok", true);
                result.addProperty("message",
                        cheapest.amount + " Stück für " + Math.round(cheapest.amount * cheapest.unitPrice) + " $ gekauft.");
                lastAction = result;
                return result;
            } finally {
                menu.unlock();
            }
        } catch (Exception e) {
            log.warn("Kauf fehlgeschlagen: {}", e.toString());
            return fail("Kauf fehlgeschlagen: " + e.getMessage());
        }
    }

    /**
     * Click a slot and wait for the window the server opens in response.
     *
     * The auction menus ignore a click whose window id already changed, so the
     * click is repeated with the freshest snapshot.
     */
    private MenuSession.Window clickAndWait(MenuSession.Window window, int slot) throws InterruptedException {
        for (int attempt = 0; attempt < 3; attempt++) {
            MenuSession.Window current = latest(window);
            if (current == null) {
                return null;
            }
            menu.click(current, slot, false);
            MenuSession.Window next = menu.await(4000);
            if (next != null && next.containerId() != current.containerId()) {
                return next;
            }
            window = current;
        }
        return null;
    }

    /**
     * Deliver every matching stack to the best buy order above a price floor.
     *
     * @return number of items handed over
     */
    public JsonObject deliverToOrder(String term, int itemId, double minUnitPrice) {
        if (term == null || term.isBlank() || itemId <= 0) {
            return fail("Order und Item angeben.");
        }
        int before = monitor.inventoryAmount(itemId);
        if (before <= 0) {
            return fail("Dieses Item liegt nicht im Rucksack.");
        }
        try {
            menu.lock();
            try {
                for (int attempt = 0; attempt < 3; attempt++) {
                    clearWindow();
                    MenuSession.Window orders = menu.open("order " + term);
                    if (orders == null) {
                        continue;
                    }
                    GuiWindow.Item best = null;
                    double bestPrice = 0;
                    for (GuiWindow.Item item : orders.items()) {
                        if (item.slot() >= 27 || item.itemId() != itemId) {
                            continue;
                        }
                        if (!item.name().toLowerCase().contains("order")) {
                            continue;
                        }
                        Double price = price(item.lore());
                        if (price != null && price > bestPrice) {
                            bestPrice = price;
                            best = item;
                        }
                    }
                    if (best == null) {
                        menu.close(orders);
                        return fail("Keine passende Order gefunden.");
                    }
                    if (bestPrice < minUnitPrice) {
                        menu.close(orders);
                        return fail("Die Order zahlt nur " + Math.round(bestPrice) + " $ pro Stück.");
                    }
                    menu.click(orders, best.slot(), false);
                    MenuSession.Window detail = menu.await(5000);
                    if (detail == null || detail.containerId() == orders.containerId()) {
                        if (detail != null) {
                            menu.close(detail);
                        }
                        continue;
                    }
                    GuiWindow.Item whole = findByWords(detail, "ganzes inventar");
                    if (whole == null) {
                        menu.close(detail);
                        continue;
                    }
                    menu.click(detail, whole.slot(), false);
                    Thread.sleep(1_500);
                    MenuSession.Window ready = menu.current();
                    GuiWindow.Item confirm = ready == null ? null : findByWords(ready, "bestätig");
                    if (confirm == null) {
                        if (ready != null) {
                            menu.close(ready);
                        }
                        continue;
                    }
                    menu.click(ready, confirm.slot(), false);
                    Thread.sleep(2_500);
                    MenuSession.Window done = menu.current();
                    if (done != null) {
                        menu.close(done);
                    }
                    int after = monitor.inventoryAmount(itemId);
                    int sold = Math.max(0, before - after);
                    JsonObject result = new JsonObject();
                    result.addProperty("ok", sold > 0);
                    result.addProperty("sold", sold);
                    result.addProperty("price", bestPrice);
                    if (sold <= 0) {
                        result.addProperty("error", "Die Lieferung wurde nicht gebucht.");
                    } else {
                        result.addProperty("message", sold + " Stück für je " + Math.round(bestPrice)
                                + " $ an die Order geliefert.");
                        lastAction = result;
                    }
                    return result;
                }
                return fail("Die Order ließ sich nicht öffnen.");
            } finally {
                menu.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Order-Lieferung unterbrochen.");
        }
    }

    /**
     * Read the own expired auctions from the tab of the own auctions.
     *
     * The auction house blocks new listings until these are collected, and the
     * editor does not list them.
     */
    public JsonObject expiredAuctions() {
        try {
            menu.lock();
            try {
                clearWindow();
                MenuSession.Window list = expiredList();
                if (list == null) {
                    return fail("Auktionsliste hat sich nicht geöffnet.");
                }
                JsonArray items = new JsonArray();
                for (GuiWindow.Item item : list.items()) {
                    if (item.slot() >= 45) {
                        continue;
                    }
                    JsonObject entry = new JsonObject();
                    entry.addProperty("slot", item.slot());
                    entry.addProperty("item_id", item.itemId());
                    entry.addProperty("amount", item.amount());
                    entry.addProperty("name", item.name());
                    JsonArray lore = new JsonArray();
                    for (String line : item.lore()) {
                        lore.add(line);
                    }
                    entry.add("lore", lore);
                    items.add(entry);
                }
                menu.close(list);
                JsonObject result = new JsonObject();
                result.addProperty("ok", true);
                result.add("items", items);
                return result;
            } finally {
                menu.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Auktionsliste unterbrochen.");
        }
    }

    /**
     * Read the running auctions of the own listings.
     */
    public JsonObject ownAuctions() {
        try {
            menu.lock();
            try {
                clearWindow();
                MenuSession.Window list = ownList("laufende");
                if (list == null) {
                    return fail("Auktionsliste hat sich nicht geöffnet.");
                }
                JsonArray items = new JsonArray();
                for (GuiWindow.Item item : list.items()) {
                    if (item.slot() >= 45 || item.lore().isEmpty()) {
                        continue;
                    }
                    JsonObject entry = new JsonObject();
                    entry.addProperty("slot", item.slot());
                    entry.addProperty("item_id", item.itemId());
                    entry.addProperty("amount", item.amount());
                    Double price = price(item.lore());
                    entry.addProperty("price", price == null ? 0 : Math.round(price));
                    entry.add("lore", loreArray(item));
                    items.add(entry);
                }
                menu.close(list);
                JsonObject result = new JsonObject();
                result.addProperty("ok", true);
                result.addProperty("count", items.size());
                result.add("items", items);
                return result;
            } finally {
                menu.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Auktionsliste unterbrochen.");
        }
    }

    /**
     * Open the own auctions and switch to the tab of the expired ones.
     */
    private MenuSession.Window expiredList() throws InterruptedException {
        return ownList("abgelaufen");
    }

    /**
     * Open the own auctions and switch to the tab with the given word.
     */
    private MenuSession.Window ownList(String wanted) throws InterruptedException {
        MenuSession.Window market = menu.open("ah");
        if (market == null) {
            return null;
        }
        GuiWindow.Item own = findByWords(market, "deine auktionen");
        if (own == null) {
            menu.close(market);
            return null;
        }
        menu.click(latest(market), own.slot(), false);
        MenuSession.Window window = menu.await(5000);
        if (window == null) {
            return null;
        }
        for (int attempt = 0; attempt < 6; attempt++) {
            GuiWindow.Item tab = findByWords(window, "deine auktionen");
            if (tab == null || activeTab(tab, wanted)) {
                return window;
            }
            menu.click(window, tab.slot(), false);
            MenuSession.Window next = menu.await(4000);
            window = next == null ? menu.current() : next;
            if (window == null) {
                return null;
            }
        }
        return window;
    }

    /**
     * Tell whether a tab item marks the given tab as active.
     */
    private static boolean activeTab(GuiWindow.Item item, String word) {
        for (String line : item.lore()) {
            String lower = line.toLowerCase();
            if (lower.startsWith(">") && lower.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Collect returned goods from expired auctions.
     *
     * The auction house blocks new listings until every expired auction is back
     * in the bag, and only the tab of the own auctions lists them. Each item is
     * taken through its detail window, one at a time, while a slot is free.
     */
    public JsonObject collectExpired() {
        try {
            menu.lock();
            try {
                int collected = 0;
                for (int attempt = 0; attempt < 40 && monitor.freeSlots() > 0; attempt++) {
                    clearWindow();
                    MenuSession.Window list = expiredList();
                    if (list == null) {
                        break;
                    }
                    int before = 0;
                    GuiWindow.Item expired = null;
                    for (GuiWindow.Item item : list.items()) {
                        if (item.slot() < 45 && hasLore(item, "zurückholen")) {
                            before++;
                            if (expired == null) {
                                expired = item;
                            }
                        }
                    }
                    if (expired == null) {
                        menu.close(list);
                        break;
                    }
                    log.info("Abholung: hole {} x {} ab.", expired.amount(), expired.itemId());
                    // the entry itself takes the item back, no detail window follows
                    menu.click(latest(list), expired.slot(), false);
                    Thread.sleep(2_000);
                    MenuSession.Window after = menu.current();
                    int left = 0;
                    if (after != null) {
                        for (GuiWindow.Item item : after.items()) {
                            if (item.slot() < 45 && hasLore(item, "zurückholen")) {
                                left++;
                            }
                        }
                        menu.close(after);
                    } else {
                        menu.close(list);
                    }
                    if (left >= before) {
                        log.info("Abholung: kein Platz im Rucksack.");
                        break;
                    }
                    collected += before - left;
                }
                log.info("Abholung: {} abgeholt.", collected);
                JsonObject result = new JsonObject();
                result.addProperty("ok", true);
                result.addProperty("collected", collected);
                result.addProperty("message", collected + " abgelaufene Angebote abgeholt.");
                if (collected > 0) {
                    lastAction = result;
                }
                return result;
            } finally {
                menu.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Abholung unterbrochen.");
        }
    }

    /**
     * List an inventory stack in the auction house at the given total price.
     */
    public JsonObject sell(int itemId, int amount, long price) {
        if (itemId <= 0 || price <= 0) {
            return fail("Item und Preis angeben.");
        }
        try {
            menu.lock();
            try {
                clearWindow();
                MenuSession.Window window = menu.open("ah");
                if (window == null) {
                    return fail("Auktionshaus hat sich nicht geöffnet.");
                }
                GuiWindow.Item create = findByWords(window, "auktion erstellen");
                if (create == null) {
                    menu.close(window);
                    return fail("Schaltfläche „Auktion erstellen“ nicht gefunden.");
                }
                menu.click(latest(window), create.slot(), false);
                MenuSession.Window editor = menu.await(8000);
                if (editor == null) {
                    return fail("Auktionsmenü hat sich nicht geöffnet.");
                }
                log.info("Auktionsmenü offen (Container {}), suche Item {}.", editor.containerId(), itemId);

                GuiWindow.Item stack = findStack(editor, itemId, amount);
                if (stack == null) {
                    menu.close(editor);
                    return fail("Item nicht im Inventar gefunden.");
                }
                menu.click(latest(editor), stack.slot(), false);
                MenuSession.Window staged = menu.await(4000);
                log.info("Item abgelegt, nächster Schritt: Preis festlegen.");
                MenuSession.Window stage = staged == null ? editor : staged;
                GuiWindow.Item priceButton = findByWords(stage, "preis festlegen");
                if (priceButton == null) {
                    cancel(stage);
                    return fail("Schaltfläche „Preis festlegen“ nicht gefunden.");
                }
                menu.click(latest(stage), priceButton.slot(), false);
                MenuSession.Window input = menu.await(4000);
                if (input == null) {
                    cancel(stage);
                    return fail("Preisfenster hat sich nicht geöffnet.");
                }

                log.info("Setze Preis auf {} $.", price);
                menu.rename(input, String.valueOf(price));
                MenuSession.Window priced = menu.await(4000);
                GuiWindow.Item confirm = priced == null ? null : findConfirm(priced);
                if (confirm == null) {
                    cancel(input);
                    return fail("Preis wurde nicht übernommen.");
                }
                menu.click(latest(priced), confirm.slot(), false);
                MenuSession.Window review = menu.await(4000);
                if (review == null) {
                    return fail("Preisprüfung hat sich nicht geöffnet.");
                }
                GuiWindow.Item publish = findByWords(review, "angebot erstellen", "auktion erstellen");
                if (publish == null) {
                    cancel(review);
                    return fail("Schaltfläche „Angebot erstellen“ nicht gefunden.");
                }
                menu.click(latest(review), publish.slot(), false);
                MenuSession.Window done = menu.await(4000);
                if (done != null) {
                    menu.close(done);
                }

                JsonObject result = action("Verkauf", String.valueOf(itemId), amount, price);
                result.addProperty("ok", true);
                result.addProperty("message", "Auktion für " + amount + " Stück zu " + price + " $ erstellt.");
                lastAction = result;
                return result;
            } finally {
                menu.unlock();
            }
        } catch (Exception e) {
            log.warn("Verkauf fehlgeschlagen: {}", e.toString());
            return fail("Verkauf fehlgeschlagen: " + e.getMessage());
        }
    }

    /**
     * Leave the auction editor without keeping the item in the staging slot.
     */
    private void cancel(MenuSession.Window window) {
        if (window == null) {
            return;
        }
        GuiWindow.Item abort = findByWords(window, "abbrechen");
        if (abort != null) {
            menu.click(window, abort.slot(), false);
            try {
                menu.await(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        menu.close(window);
    }

    /**
     * Close whatever window is left over from an earlier action.
     */
    private void clearWindow() throws InterruptedException {
        MenuSession.Window open = menu.current();
        if (open == null) {
            return;
        }
        menu.close(open);
        Thread.sleep(1000);
    }

    /**
     * Wait until the auction window actually contains offers.
     */
    private MenuSession.Window awaitListings(MenuSession.Window window) throws InterruptedException {
        MenuSession.Window previous = null;
        MenuSession.Window stable = null;
        for (int attempt = 0; attempt < 16; attempt++) {
            MenuSession.Window current = menu.current();
            if (current != null && current.containerId() == window.containerId()
                    && current.items().stream().anyMatch(item -> item.slot() < 45 && item.amount() > 0)) {
                if (previous != null && previous.containerId() == current.containerId()
                        && previous.stateId() == current.stateId()
                        && previous.items().size() == current.items().size()) {
                    return current;
                }
                stable = current;
            } else {
                stable = null;
            }
            previous = current;
            Thread.sleep(350);
        }
        return stable != null ? stable : window;
    }

    /**
     * Newest state of the same container, so clicks carry a valid state id.
     */
    private MenuSession.Window latest(MenuSession.Window fallback) {
        MenuSession.Window current = menu.current();
        if (current == null) {
            return fallback;
        }
        if (fallback == null || current.containerId() == fallback.containerId()) {
            return current;
        }
        return fallback;
    }


    private static JsonArray loreArray(GuiWindow.Item item) {
        JsonArray lore = new JsonArray();
        for (String line : item.lore()) {
            lore.add(line);
        }
        return lore;
    }

    private static boolean hasLore(GuiWindow.Item item, String word) {
        for (String line : item.lore()) {
            if (line.toLowerCase().contains(word)) {
                return true;
            }
        }
        return false;
    }




    private GuiWindow.Item findStack(MenuSession.Window window, int itemId, int amount) {
        GuiWindow.Item best = null;
        for (GuiWindow.Item item : window.items()) {
            if (item.itemId() != itemId || item.amount() <= 0 || item.slot() < PLAYER_AREA_START) {
                continue;
            }
            if (best == null
                    || Math.abs(item.amount() - amount) < Math.abs(best.amount() - amount)) {
                best = item;
            }
        }
        return best;
    }

    private List<Listing> listings(MenuSession.Window window, int itemId) {
        List<Listing> result = new ArrayList<>();
        for (GuiWindow.Item item : window.items()) {
            if (item.slot() >= 45 || item.amount() <= 0) {
                continue;
            }
            if (itemId > 0 && item.itemId() != itemId) {
                continue;
            }
            Double price = price(item.lore());
            if (price == null) {
                continue;
            }
            result.add(new Listing(item.itemId(), item.slot(), item.amount(), price / item.amount()));
        }
        return result;
    }

    private GuiWindow.Item findConfirm(MenuSession.Window window) {
        return findByWords(window, CONFIRM_WORDS);
    }

    private int findCancelSlot(MenuSession.Window window) {
        GuiWindow.Item abort = findByWords(window, "abbrechen");
        return abort == null ? 2 : abort.slot();
    }

    private GuiWindow.Item findByWords(MenuSession.Window window, String... words) {
        for (GuiWindow.Item item : window.items()) {
            String name = item.name() == null ? "" : item.name().toLowerCase();
            for (String word : words) {
                if (name.contains(word)) {
                    return item;
                }
            }
        }
        return null;
    }

    private static Double price(List<String> lore) {
        for (String line : lore) {
            Matcher matcher = PRICE.matcher(line);
            if (matcher.find()) {
                String digits = matcher.group(1).replaceAll("[^0-9]", "");
                if (!digits.isEmpty()) {
                    return Double.parseDouble(digits);
                }
            }
        }
        return null;
    }

    private JsonObject action(String kind, String term, int amount, double price) {
        JsonObject json = idle();
        json.addProperty("ok", false);
        json.addProperty("kind", kind);
        json.addProperty("term", term);
        json.addProperty("amount", amount);
        json.addProperty("price", price);
        json.addProperty("at", LocalDateTime.now().withNano(0).toString());
        return json;
    }

    private JsonObject fail(String message) {
        JsonObject json = idle();
        json.addProperty("ok", false);
        json.addProperty("error", message);
        json.addProperty("at", LocalDateTime.now().withNano(0).toString());
        lastAction = json;
        return json;
    }

    private static JsonObject idle() {
        JsonObject json = new JsonObject();
        json.addProperty("ok", false);
        json.addProperty("kind", "idle");
        return json;
    }

    private record Listing(int itemId, int slot, int amount, double unitPrice) {
    }
}
