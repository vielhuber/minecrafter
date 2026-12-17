package de.vielhuber.minecrafter;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Collects live data about the bot for the web dashboard.
 */
public final class BotMonitor {
    private static final Logger log = LoggerFactory.getLogger(BotMonitor.class);

    private static final int MAX_CHAT_LINES = 200;
    private static final int MAX_TRAIL_POINTS = 400;
    private static final int PLAYER_SLOTS = 46;

    private final long startedAt = System.currentTimeMillis();
    private final Deque<String> chat = new ArrayDeque<>();
    private final List<double[]> trail = new ArrayList<>();
    private final ItemStack[] slots = new ItemStack[PLAYER_SLOTS];
    private List<String> itemNames = List.of();
    private final Map<Integer, String> learnedNames = new LinkedHashMap<>();
    private final Map<UUID, String> players = new LinkedHashMap<>();
    private Path namesFile;
    private Long balance;
    private String balanceCurrency = "$";
    private String balanceUpdatedAt = "";
    private List<String> balanceRaw = List.of();
    private JsonObject market;
    private BotState state = BotState.STARTING;
    private String username = "";
    private String event = "";
    private String dimension = "";
    private double x;
    private double y;
    private double z;
    private boolean hasPosition;
    private float health = -1;
    private int food = -1;
    private int level;

    public synchronized void state(BotState state) {
        this.state = state;
    }

    public synchronized void username(String username) {
        this.username = username;
    }

    public synchronized String usernameValue() {
        return username;
    }

    public synchronized void playerJoined(UUID id, String name) {
        if (id != null && name != null && !name.isBlank()) {
            players.put(id, name);
        }
    }

    public synchronized void playerLeft(UUID id) {
        if (id != null) {
            players.remove(id);
        }
    }

    public synchronized void clearPlayers() {
        players.clear();
    }

    public synchronized boolean online(String name) {
        return name != null && !name.isBlank()
                && players.values().stream().anyMatch(player -> player.equalsIgnoreCase(name));
    }

    /**
     * Known player names from the server tab list.
     */
    public synchronized java.util.List<String> playerNames() {
        return new java.util.ArrayList<>(players.values());
    }

    private int populationOnline = -1;
    private int populationMax = -1;
    private Boolean targetOnline;
    private long targetChecked;

    /**
     * Remember what the server answered about the teleport target.
     */
    public synchronized void targetPresence(boolean online) {
        targetOnline = online;
        targetChecked = System.currentTimeMillis();
    }

    /**
     * Presence from the server answer, valid for fifteen minutes.
     */
    public synchronized Boolean recentTargetPresence() {
        if (targetOnline == null || System.currentTimeMillis() - targetChecked > 15 * 60_000L) {
            return null;
        }
        return targetOnline;
    }

    /**
     * Player count reported by the server status endpoint.
     */
    public synchronized void population(int online, int max) {
        this.populationOnline = online;
        this.populationMax = max;
    }

    public synchronized int populationOnline() {
        return populationOnline;
    }

    public synchronized int populationMax() {
        return populationMax;
    }

    public synchronized int onlineCount() {
        return players.size();
    }

    public synchronized void event(String event) {
        this.event = event;
    }

    public synchronized void joined(String dimension) {
        this.dimension = dimension;
    }

    public synchronized void position(double x, double y, double z) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.hasPosition = true;

        if (trail.isEmpty()) {
            trail.add(new double[]{x, z});
            return;
        }
        double[] last = trail.get(trail.size() - 1);
        if (Math.hypot(x - last[0], z - last[1]) < 2) {
            return;
        }
        trail.add(new double[]{x, z});
        if (trail.size() > MAX_TRAIL_POINTS) {
            trail.remove(0);
        }
    }

    public synchronized void health(float health, int food) {
        this.health = health;
        this.food = food;
    }

    public synchronized void experience(int level) {
        this.level = level;
    }

    public synchronized void chat(String line) {
        chat.addLast(line);
        while (chat.size() > MAX_CHAT_LINES) {
            chat.removeFirst();
        }
    }

    public synchronized void itemNames(List<String> names) {
        this.itemNames = List.copyOf(names);
    }

    /**
     * Remember an item name that was read from a server menu.
     */
    public synchronized void learnedName(int itemId, String name) {
        if (itemId <= 0 || name == null || name.isBlank()) {
            return;
        }
        learnedNames.put(itemId, name);
        saveNames();
    }

    /**
     * Load item names that were learned in earlier runs.
     */
    public synchronized void loadNames(Path path) {
        this.namesFile = path;
        if (!Files.isRegularFile(path)) {
            return;
        }
        try {
            JsonObject json = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
            for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
                try {
                    learnedNames.put(Integer.parseInt(entry.getKey()), entry.getValue().getAsString());
                } catch (NumberFormatException ignored) {
                    // skip malformed entries
                }
            }
            log.info("Item-Namen geladen: {}", learnedNames.size());
        } catch (IOException | RuntimeException e) {
            log.warn("Item-Namen konnten nicht geladen werden: {}", e.toString());
        }
    }

    private void saveNames() {
        if (namesFile == null) {
            return;
        }
        try {
            JsonObject json = new JsonObject();
            for (Map.Entry<Integer, String> entry : learnedNames.entrySet()) {
                json.addProperty(String.valueOf(entry.getKey()), entry.getValue());
            }
            Files.createDirectories(namesFile.getParent());
            Files.writeString(namesFile, json.toString());
        } catch (IOException e) {
            log.warn("Item-Namen konnten nicht gespeichert werden: {}", e.toString());
        }
    }

    /**
     * Empty slots in the main inventory and the hotbar.
     */
    /**
     * First occupied slot holding the given item, or -1.
     */
    public synchronized int slotOf(int itemId) {
        for (int slot = 9; slot < 45; slot++) {
            ItemStack stack = slots[slot];
            if (!empty(stack) && stack.getId() == itemId) {
                return slot;
            }
        }
        return -1;
    }

    public synchronized int freeSlots() {
        int free = 0;
        for (int slot = 9; slot < 45; slot++) {
            if (empty(slots[slot])) {
                free++;
            }
        }
        return free;
    }

    public synchronized void inventory(ItemStack[] items) {
        Arrays.fill(slots, null);
        int count = Math.min(items.length, PLAYER_SLOTS);
        for (int slot = 0; slot < count; slot++) {
            slots[slot] = empty(items[slot]) ? null : items[slot];
        }
    }

    public synchronized void inventorySlot(int slot, ItemStack item) {
        if (slot < 0 || slot >= PLAYER_SLOTS) {
            return;
        }
        slots[slot] = empty(item) ? null : item;
    }

    public synchronized void balance(long value, String currency, List<String> raw) {
        this.balance = value;
        this.balanceCurrency = currency == null || currency.isBlank() ? "$" : currency;
        this.balanceUpdatedAt = LocalDateTime.now().withNano(0).toString();
        this.balanceRaw = List.copyOf(raw);
    }

    public synchronized long balanceValue() {
        return balance == null ? 0 : balance;
    }

    public synchronized void market(JsonObject market) {
        this.market = market;
    }

    /**
     * Balance and inventory in the shape written to run/capital.json.
     */
    public synchronized JsonObject capital() {
        JsonObject json = new JsonObject();
        json.addProperty("balance", balance);
        json.addProperty("currency", balanceCurrency);
        json.addProperty("balance_updated_at", balanceUpdatedAt);
        JsonArray raw = new JsonArray();
        for (String line : balanceRaw) {
            raw.add(line);
        }
        json.add("balance_raw", raw);
        json.add("inventory", inventory());
        json.addProperty("updated_at", LocalDateTime.now().withNano(0).toString());
        return json;
    }

    public synchronized JsonObject snapshot(String server) {
        JsonObject json = new JsonObject();
        json.addProperty("state", state.name());
        json.addProperty("server", server);
        json.addProperty("username", username);
        json.addProperty("uptime_seconds", (System.currentTimeMillis() - startedAt) / 1000);
        json.addProperty("event", event);
        json.addProperty("health", health);
        json.addProperty("food", food);
        json.addProperty("level", level);
        json.addProperty("dimension", dimension);
        json.addProperty("has_position", hasPosition);
        json.addProperty("x", Math.round(x * 10) / 10.0);
        json.addProperty("y", Math.round(y * 10) / 10.0);
        json.addProperty("z", Math.round(z * 10) / 10.0);

        JsonArray chatArray = new JsonArray();
        for (String line : chat) {
            chatArray.add(line);
        }
        json.add("chat", chatArray);

        JsonArray trailArray = new JsonArray();
        for (double[] point : trail) {
            JsonArray pair = new JsonArray();
            pair.add(Math.round(point[0] * 10) / 10.0);
            pair.add(Math.round(point[1] * 10) / 10.0);
            trailArray.add(pair);
        }
        json.add("trail", trailArray);

        JsonObject balanceJson = new JsonObject();
        balanceJson.addProperty("value", balance);
        balanceJson.addProperty("currency", balanceCurrency);
        balanceJson.addProperty("updated_at", balanceUpdatedAt);
        json.add("balance", balanceJson);
        json.add("inventory", inventory());
        if (market == null) {
            JsonObject disabled = new JsonObject();
            disabled.addProperty("ok", false);
            disabled.addProperty("error", "Scanner ist ausgeschaltet.");
            json.add("market", disabled);
        } else {
            json.add("market", market);
        }
        return json;
    }

    /**
     * Total amount of one item id in the inventory.
     */
    /**
     * Item ids currently in the bag, without duplicates.
     */
    public synchronized java.util.List<Integer> inventoryItemIds() {
        java.util.Set<Integer> ids = new java.util.LinkedHashSet<>();
        for (ItemStack stack : slots) {
            if (!empty(stack)) {
                ids.add(stack.getId());
            }
        }
        return new java.util.ArrayList<>(ids);
    }

    public synchronized int inventoryAmount(int itemId) {
        int total = 0;
        for (ItemStack stack : slots) {
            if (!empty(stack) && stack.getId() == itemId) {
                total += stack.getAmount();
            }
        }
        return total;
    }

    private JsonArray inventory() {
        Map<Integer, Integer> totals = new LinkedHashMap<>();
        for (ItemStack stack : slots) {
            if (empty(stack)) {
                continue;
            }
            totals.merge(stack.getId(), stack.getAmount(), Integer::sum);
        }

        List<Map.Entry<Integer, Integer>> entries = new ArrayList<>(totals.entrySet());
        entries.sort(Map.Entry.<Integer, Integer>comparingByValue(Comparator.reverseOrder()));

        JsonArray array = new JsonArray();
        for (Map.Entry<Integer, Integer> entry : entries) {
            int id = entry.getKey();
            JsonObject item = new JsonObject();
            item.addProperty("item", itemName(id));
            item.addProperty("id", id);
            item.addProperty("amount", entry.getValue());
            array.add(item);
        }
        return array;
    }

    /**
     * Best known display name for an item id.
     */
    private String itemName(int id) {
        if (id > 0 && id < itemNames.size()) {
            return itemNames.get(id).replace("minecraft:", "");
        }
        return learnedNames.getOrDefault(id, "item_" + id);
    }

    private static boolean empty(ItemStack stack) {
        return stack == null || stack.getId() <= 0 || stack.getAmount() <= 0;
    }
}
