package de.vielhuber.minecrafter;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * HTTP dashboard and action bridge for the live bot.
 */
public final class WebDashboard {
    private static final Logger log = LoggerFactory.getLogger(WebDashboard.class);

    private final HttpServer server;
    private final ExecutorService executor;
    private final BotMonitor monitor;
    private final MenuSession menu;
    private final TradingService trading;
    private final Autotrader trader;
    private final Config config;
    private final String serverAddress;
    private final String username;
    private final String password;
    private final byte[] page;
    private final MoneyLog moneyLog;

    public WebDashboard(BotMonitor monitor, MenuSession menu, TradingService trading,
                        Autotrader trader, Config config, String serverAddress,
                        MoneyLog moneyLog) throws IOException {
        this.monitor = monitor;
        this.menu = menu;
        this.trading = trading;
        this.trader = trader;
        this.config = config;
        this.moneyLog = moneyLog;
        this.serverAddress = serverAddress;
        this.username = config.web.username == null ? "" : config.web.username;
        this.password = config.web.password == null ? "" : config.web.password;
        this.page = loadPage();
        this.server = HttpServer.create(new InetSocketAddress(config.web.host, config.web.port), 0);
        this.executor = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "dashboard");
            thread.setDaemon(true);
            return thread;
        });

        server.createContext("/", this::handlePage);
        server.createContext("/api/status", this::handleStatus);
        server.createContext("/api/market", this::handleMarket);
        server.createContext("/api/window", this::handleWindow);
        server.createContext("/api/command", this::handleCommand);
        server.createContext("/api/trade/expired", exchange -> sendJson(exchange, 200, trading.expiredAuctions()));
        server.createContext("/api/trade/listings", exchange -> sendJson(exchange, 200, trading.ownAuctions()));
        server.createContext("/api/trade/collect",
                exchange -> sendJson(exchange, 200, trading.collectExpired()));
        server.createContext("/api/trade/deliver", exchange -> {
            JsonObject body = readJson(exchange);
            sendJson(exchange, 200, trading.deliverToOrder(string(body, "term"),
                    body.has("item_id") ? body.get("item_id").getAsInt() : 0,
                    body.has("min_price") ? body.get("min_price").getAsDouble() : 0));
        });
        server.createContext("/api/click", this::handleClick);
        server.createContext("/api/trade/buy", this::handleBuy);
        server.createContext("/api/trade/sell", this::handleSell);
        server.createContext("/api/trader", this::handleTrader);
        server.createContext("/api/config", this::handleConfig);
        server.createContext("/api/history", this::handleHistory);
        server.createContext("/api/chat", this::handleChat);
        server.createContext("/api/teleport", this::handleTeleport);
        server.createContext("/favicon.ico", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.setExecutor(executor);
    }

    public void start() {
        server.start();
        log.info("Live-Ansicht: http://{}:{} (Konfiguration: web.host / web.port)",
                server.getAddress().getHostString(), server.getAddress().getPort());
    }

    public void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handlePage(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        if (!"/".equals(exchange.getRequestURI().getPath())) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        send(exchange, 200, "text/html; charset=utf-8", page);
    }

    private void handleStatus(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        JsonObject snapshot = monitor.snapshot(serverAddress);
        snapshot.add("trading", trading.state());
        snapshot.add("trader", trader.state());
        String target = config.bot.teleport_to == null
                ? "" : config.bot.teleport_to.replaceFirst("^@", "");
        snapshot.addProperty("target", target);
        Boolean seen = monitor.recentTargetPresence();
        snapshot.addProperty("target_online", seen != null ? seen : monitor.online(target));
        snapshot.addProperty("free_slots", monitor.freeSlots());
        snapshot.addProperty("players_online", monitor.populationOnline());
        snapshot.addProperty("players_max", monitor.populationMax());
        snapshot.add("sales_grid", moneyLog.salesGrid());
        snapshot.addProperty("sale_count", moneyLog.saleCount());
        com.google.gson.JsonArray names = new com.google.gson.JsonArray();
        for (String name : monitor.playerNames()) {
            names.add(name);
        }
        snapshot.add("player_names", names);
        byte[] body = snapshot.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        send(exchange, 200, "application/json; charset=utf-8", body);
    }

    /**
     * Latest market feed written by the in-game reader.
     */
    private void handleMarket(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        Path path = Path.of(config.market.snapshot);
        if (!Files.isRegularFile(path)) {
            sendJson(exchange, 404, error("Noch keine Marktdaten gelesen."));
            return;
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        send(exchange, 200, "application/json; charset=utf-8", Files.readAllBytes(path));
    }

    /**
     * Current server window for debugging and manual clicks.
     */
    private void handleWindow(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        MenuSession.Window window = menu.current();
        JsonObject json = new JsonObject();
        json.addProperty("open", window != null);
        if (window != null) {
            json.addProperty("container_id", window.containerId());
            json.addProperty("state_id", window.stateId());
            JsonArray items = new JsonArray();
            for (GuiWindow.Item item : window.items()) {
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
            json.add("items", items);
        }
        sendJson(exchange, 200, json);
    }

    /**
     * Send a whitelisted market command for diagnostics.
     */
    private void handleCommand(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        if (isGet(exchange)) {
            sendJson(exchange, 405, error("POST erwartet."));
            return;
        }
        JsonObject body = readJson(exchange);
        String command = string(body, "command");
        if (command == null || !allowed(command)) {
            sendJson(exchange, 400, error("Befehl nicht erlaubt."));
            return;
        }
        JsonObject result = new JsonObject();
        try {
            menu.lock();
            try {
                menu.clear();
                menu.command(command);
                MenuSession.Window window = menu.await(6000);
                result.addProperty("opened", window != null);
                if (window != null) {
                    result.addProperty("container_id", window.containerId());
                }
            } finally {
                menu.unlock();
            }
            result.addProperty("ok", true);
        } catch (Exception e) {
            result.addProperty("ok", false);
            result.addProperty("error", e.toString());
        }
        sendJson(exchange, 200, result);
    }

    private void handleClick(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        if (isGet(exchange)) {
            sendJson(exchange, 405, error("POST erwartet."));
            return;
        }
        JsonObject body = readJson(exchange);
        MenuSession.Window window = menu.current();
        if (window == null) {
            sendJson(exchange, 409, error("Kein Menü offen."));
            return;
        }
        int slot = body.has("slot") ? body.get("slot").getAsInt() : -1;
        boolean right = body.has("right") && body.get("right").getAsBoolean();
        JsonObject result = new JsonObject();
        result.addProperty("ok", menu.click(window, slot, right));
        result.addProperty("slot", slot);
        sendJson(exchange, 200, result);
    }

    /**
     * Stored money history for the chart.
     */
    private void handleHistory(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        Path path = Path.of("run", "history.json");
        if (!Files.isRegularFile(path)) {
            sendJson(exchange, 404, error("Noch kein Verlauf vorhanden."));
            return;
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        send(exchange, 200, "application/json; charset=utf-8", Files.readAllBytes(path));
    }

    /**
     * Read or change the live configuration.
     */
    private void handleConfig(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if (isGet(exchange)) {
            sendJson(exchange, 200, configJson());
            return;
        }
        JsonObject body = readJson(exchange);
        Config next = copy(config);
        try {
            applyBody(next, body);
        } catch (RuntimeException e) {
            sendJson(exchange, 400, error("Ungültiger Wert: " + e.getMessage()));
            return;
        }
        Path file = Path.of("config.yaml");
        Path temporary = file.resolveSibling("config.yaml.tmp");
        try {
            Files.writeString(temporary, yaml(next), StandardCharsets.UTF_8);
            Config.load(temporary);
            Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            Files.deleteIfExists(temporary);
            sendJson(exchange, 400, error("Einstellungen ungültig: " + e.getMessage()));
            return;
        }
        copyInto(config, next);
        log.info("Einstellungen in config.yaml gespeichert.");
        JsonObject result = configJson();
        result.addProperty("ok", true);
        result.addProperty("message", "Gespeichert.");
        sendJson(exchange, 200, result);
    }

    /**
     * Current configuration without the stored passwords.
     */
    private JsonObject configJson() {
        JsonObject json = new JsonObject();

        JsonObject server = new JsonObject();
        server.addProperty("address", config.server.address);
        server.addProperty("port", config.server.port);
        json.add("server", server);

        JsonObject auth = new JsonObject();
        auth.addProperty("mode", config.auth.mode);
        auth.addProperty("email", config.auth.email);
        auth.addProperty("has_password", config.auth.password != null && !config.auth.password.isBlank());
        json.add("auth", auth);

        JsonObject bot = new JsonObject();
        bot.addProperty("name", config.bot.name);
        bot.addProperty("reconnect_delay_seconds", config.bot.reconnect_delay_seconds);
        bot.addProperty("teleport_to", config.bot.teleport_to);
        bot.addProperty("teleport_command", config.bot.teleport_command);
        bot.addProperty("dm_command", config.bot.dm_command);
        bot.addProperty("balance_command", config.bot.balance_command);
        json.add("bot", bot);

        JsonObject web = new JsonObject();
        web.addProperty("enabled", config.web.enabled);
        web.addProperty("host", config.web.host);
        web.addProperty("port", config.web.port);
        web.addProperty("username", config.web.username);
        web.addProperty("has_password", config.web.password != null && !config.web.password.isBlank());
        json.add("web", web);

        JsonObject market = new JsonObject();
        market.addProperty("enabled", config.market.enabled);
        market.addProperty("url", config.market.url);
        market.addProperty("snapshot", config.market.snapshot);
        market.addProperty("refresh_seconds", config.market.refresh_seconds);
        market.addProperty("scan_minutes", config.market.scan_minutes);
        market.addProperty("scan_batch", config.market.scan_batch);
        JsonArray watchlist = new JsonArray();
        for (String term : config.market.watchlist) {
            watchlist.add(term);
        }
        market.add("watchlist", watchlist);
        json.add("market", market);

        JsonObject trader = new JsonObject();
        trader.addProperty("enabled", config.trader.enabled);
        trader.addProperty("interval_seconds", config.trader.interval_seconds);
        trader.addProperty("reserve", config.trader.reserve);
        trader.addProperty("max_cost_share", config.trader.max_cost_share);
        trader.addProperty("max_trade", config.trader.max_trade);
        trader.addProperty("max_trade_share", config.trader.max_trade_share);
        trader.addProperty("min_margin", config.trader.min_margin);
        trader.addProperty("order_fallback_hours", config.trader.order_fallback_hours);
        json.add("trader", trader);

        JsonObject notify = new JsonObject();
        notify.addProperty("enabled", config.notify.enabled);
        notify.addProperty("interval_minutes", config.notify.interval_minutes);
        json.add("notify", notify);

        JsonArray restart = new JsonArray();
        restart.add("server");
        restart.add("auth");
        restart.add("web");
        restart.add("market");
        json.add("restart_sections", restart);
        return json;
    }

    /**
     * Overwrite the configuration fields that the request carries.
     */
    private static void applyBody(Config target, JsonObject body) {
        if (body.has("server")) {
            JsonObject value = body.getAsJsonObject("server");
            target.server.address = string(value, "address", target.server.address);
            target.server.port = integer(value, "port", target.server.port);
        }
        if (body.has("auth")) {
            JsonObject value = body.getAsJsonObject("auth");
            target.auth.mode = string(value, "mode", target.auth.mode);
            target.auth.email = string(value, "email", target.auth.email);
            String password = string(value, "password", "");
            if (!password.isBlank()) {
                target.auth.password = password;
            }
        }
        if (body.has("bot")) {
            JsonObject value = body.getAsJsonObject("bot");
            target.bot.name = string(value, "name", target.bot.name);
            target.bot.reconnect_delay_seconds = integer(value, "reconnect_delay_seconds",
                    target.bot.reconnect_delay_seconds);
            target.bot.teleport_to = string(value, "teleport_to", target.bot.teleport_to);
            target.bot.teleport_command = string(value, "teleport_command", target.bot.teleport_command);
            target.bot.dm_command = string(value, "dm_command", target.bot.dm_command);
            target.bot.balance_command = string(value, "balance_command", target.bot.balance_command);
        }
        if (body.has("web")) {
            JsonObject value = body.getAsJsonObject("web");
            target.web.enabled = bool(value, "enabled", target.web.enabled);
            target.web.host = string(value, "host", target.web.host);
            target.web.port = integer(value, "port", target.web.port);
            target.web.username = string(value, "username", target.web.username);
            String password = string(value, "password", "");
            if (!password.isBlank()) {
                target.web.password = password;
            }
        }
        if (body.has("market")) {
            JsonObject value = body.getAsJsonObject("market");
            target.market.enabled = bool(value, "enabled", target.market.enabled);
            target.market.url = string(value, "url", target.market.url);
            target.market.snapshot = string(value, "snapshot", target.market.snapshot);
            target.market.refresh_seconds = integer(value, "refresh_seconds",
                    target.market.refresh_seconds);
            target.market.scan_minutes = integer(value, "scan_minutes", target.market.scan_minutes);
            target.market.scan_batch = integer(value, "scan_batch", target.market.scan_batch);
            if (value.has("watchlist") && value.get("watchlist").isJsonArray()) {
                List<String> terms = new ArrayList<>();
                for (com.google.gson.JsonElement element : value.getAsJsonArray("watchlist")) {
                    String term = element.getAsString().trim();
                    if (!term.isEmpty()) {
                        terms.add(term);
                    }
                }
                target.market.watchlist = terms;
            }
        }
        if (body.has("trader")) {
            JsonObject value = body.getAsJsonObject("trader");
            target.trader.enabled = bool(value, "enabled", target.trader.enabled);
            target.trader.interval_seconds = integer(value, "interval_seconds",
                    target.trader.interval_seconds);
            target.trader.reserve = (int) Math.round(number(value, "reserve", target.trader.reserve));
            target.trader.max_cost_share = number(value, "max_cost_share",
                    target.trader.max_cost_share);
            target.trader.max_trade = Math.round(number(value, "max_trade", target.trader.max_trade));
            target.trader.max_trade_share = number(value, "max_trade_share",
                    target.trader.max_trade_share);
            target.trader.min_margin = number(value, "min_margin", target.trader.min_margin);
            target.trader.order_fallback_hours = number(value, "order_fallback_hours",
                    target.trader.order_fallback_hours);
        }
        if (body.has("notify")) {
            JsonObject value = body.getAsJsonObject("notify");
            target.notify.enabled = bool(value, "enabled", target.notify.enabled);
            target.notify.interval_minutes = integer(value, "interval_minutes",
                    target.notify.interval_minutes);
        }
    }

    private static String string(JsonObject json, String key, String fallback) {
        return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsString() : fallback;
    }

    private static int integer(JsonObject json, String key, int fallback) {
        try {
            return json.has(key) ? json.get(key).getAsInt() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static double number(JsonObject json, String key, double fallback) {
        try {
            return json.has(key) ? json.get(key).getAsDouble() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static boolean bool(JsonObject json, String key, boolean fallback) {
        try {
            return json.has(key) ? json.get(key).getAsBoolean() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static Config copy(Config source) {
        return new org.yaml.snakeyaml.Yaml().loadAs(yaml(source), Config.class);
    }

    private static void copyInto(Config target, Config source) {
        target.server.address = source.server.address;
        target.server.port = source.server.port;
        target.auth.mode = source.auth.mode;
        target.auth.email = source.auth.email;
        target.auth.password = source.auth.password;
        target.auth.cache = source.auth.cache;
        target.bot.name = source.bot.name;
        target.bot.reconnect_delay_seconds = source.bot.reconnect_delay_seconds;
        target.bot.teleport_to = source.bot.teleport_to;
        target.bot.teleport_command = source.bot.teleport_command;
        target.bot.balance_command = source.bot.balance_command;
        target.bot.dm_command = source.bot.dm_command;
        target.web.enabled = source.web.enabled;
        target.web.host = source.web.host;
        target.web.port = source.web.port;
        target.web.username = source.web.username;
        target.web.password = source.web.password;
        target.market.enabled = source.market.enabled;
        target.market.url = source.market.url;
        target.market.snapshot = source.market.snapshot;
        target.market.refresh_seconds = source.market.refresh_seconds;
        target.market.scan_minutes = source.market.scan_minutes;
        target.market.scan_batch = source.market.scan_batch;
        target.market.watchlist = new ArrayList<>(source.market.watchlist);
        target.trader.enabled = source.trader.enabled;
        target.trader.interval_seconds = source.trader.interval_seconds;
        target.trader.reserve = source.trader.reserve;
        target.trader.max_cost_share = source.trader.max_cost_share;
        target.trader.max_trade = source.trader.max_trade;
        target.trader.max_trade_share = source.trader.max_trade_share;
        target.trader.min_margin = source.trader.min_margin;
        target.trader.order_fallback_hours = source.trader.order_fallback_hours;
        target.notify.enabled = source.notify.enabled;
        target.notify.interval_minutes = source.notify.interval_minutes;
    }

    private static String yaml(Config source) {
        Map<String, Object> root = new LinkedHashMap<>();

        Map<String, Object> server = new LinkedHashMap<>();
        server.put("address", source.server.address);
        server.put("port", source.server.port);
        root.put("server", server);

        Map<String, Object> auth = new LinkedHashMap<>();
        auth.put("mode", source.auth.mode);
        auth.put("email", source.auth.email);
        auth.put("password", source.auth.password);
        auth.put("cache", source.auth.cache);
        root.put("auth", auth);

        Map<String, Object> bot = new LinkedHashMap<>();
        bot.put("name", source.bot.name);
        bot.put("reconnect_delay_seconds", source.bot.reconnect_delay_seconds);
        bot.put("teleport_to", source.bot.teleport_to);
        bot.put("teleport_command", source.bot.teleport_command);
        bot.put("dm_command", source.bot.dm_command);
        bot.put("balance_command", source.bot.balance_command);
        root.put("bot", bot);

        Map<String, Object> web = new LinkedHashMap<>();
        web.put("enabled", source.web.enabled);
        web.put("host", source.web.host);
        web.put("port", source.web.port);
        web.put("username", source.web.username);
        web.put("password", source.web.password);
        root.put("web", web);

        Map<String, Object> market = new LinkedHashMap<>();
        market.put("enabled", source.market.enabled);
        market.put("url", source.market.url);
        market.put("snapshot", source.market.snapshot);
        market.put("refresh_seconds", source.market.refresh_seconds);
        market.put("scan_minutes", source.market.scan_minutes);
        market.put("scan_batch", source.market.scan_batch);
        market.put("watchlist", source.market.watchlist);
        root.put("market", market);

        Map<String, Object> trader = new LinkedHashMap<>();
        trader.put("enabled", source.trader.enabled);
        trader.put("interval_seconds", source.trader.interval_seconds);
        trader.put("reserve", source.trader.reserve);
        trader.put("max_cost_share", source.trader.max_cost_share);
        trader.put("max_trade", source.trader.max_trade);
        trader.put("max_trade_share", source.trader.max_trade_share);
        trader.put("min_margin", source.trader.min_margin);
        trader.put("order_fallback_hours", source.trader.order_fallback_hours);
        root.put("trader", trader);

        Map<String, Object> notify = new LinkedHashMap<>();
        notify.put("enabled", source.notify.enabled);
        notify.put("interval_minutes", source.notify.interval_minutes);
        root.put("notify", notify);

        org.yaml.snakeyaml.DumperOptions options = new org.yaml.snakeyaml.DumperOptions();
        options.setDefaultFlowStyle(org.yaml.snakeyaml.DumperOptions.FlowStyle.BLOCK);
        options.setIndent(2);
        options.setPrettyFlow(true);
        return new org.yaml.snakeyaml.Yaml(options).dump(root);
    }

    /**
     * Turn the autotrader on or off.
     */
    private void handleTrader(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        if (isGet(exchange)) {
            sendJson(exchange, 200, trader.state());
            return;
        }
        JsonObject body = readJson(exchange);
        if (!body.has("enabled")) {
            sendJson(exchange, 400, error("enabled fehlt."));
            return;
        }
        trader.setEnabled(body.get("enabled").getAsBoolean());
        log.info("Autotrader {}", trader.state().get("enabled").getAsBoolean() ? "eingeschaltet" : "ausgeschaltet");
        sendJson(exchange, 200, trader.state());
    }

    /**
     * Send a chat message in the live session.
     */
    private void handleChat(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        if (isGet(exchange)) {
            sendJson(exchange, 405, error("POST erwartet."));
            return;
        }
        String message = string(readJson(exchange), "message");
        if (message == null || message.isBlank()) {
            sendJson(exchange, 400, error("Bitte eine Nachricht eingeben."));
            return;
        }
        if (message.length() > 256) {
            message = message.substring(0, 256);
        }
        if (!menu.chat(message)) {
            sendJson(exchange, 409, error("Der Bot ist gerade nicht verbunden."));
            return;
        }
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("message", message);
        sendJson(exchange, 200, result);
    }

    /**
     * Send the configured teleport request again.
     */
    private void handleTeleport(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        if (isGet(exchange)) {
            sendJson(exchange, 405, error("POST erwartet."));
            return;
        }
        JsonObject result = new JsonObject();
        result.addProperty("target", config.bot.teleport_to);
        result.addProperty("ok", menu.teleport());
        if (!result.get("ok").getAsBoolean()) {
            result.addProperty("error", "Der Bot ist gerade nicht verbunden.");
        }
        sendJson(exchange, result.get("ok").getAsBoolean() ? 200 : 409, result);
    }

    private void handleBuy(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        if (isGet(exchange)) {
            sendJson(exchange, 405, error("POST erwartet."));
            return;
        }
        JsonObject body = readJson(exchange);
        String term = string(body, "term");
        int itemId = body.has("item_id") ? body.get("item_id").getAsInt() : 0;
        boolean dry = body.has("dry") && body.get("dry").getAsBoolean();
        sendJson(exchange, 200, trading.buy(term, itemId, dry));
    }

    private void handleSell(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            return;
        }
        if (isGet(exchange)) {
            sendJson(exchange, 405, error("POST erwartet."));
            return;
        }
        JsonObject body = readJson(exchange);
        int itemId = body.has("item_id") ? body.get("item_id").getAsInt() : 0;
        int amount = body.has("amount") ? body.get("amount").getAsInt() : 1;
        long price = body.has("price") ? body.get("price").getAsLong() : 0;
        sendJson(exchange, 200, trading.sell(itemId, amount, price));
    }

    private static boolean allowed(String command) {
        String lower = command.trim().toLowerCase();
        return lower.equals("ah") || lower.startsWith("ah ")
                || lower.equals("order") || lower.startsWith("order ")
                || lower.equals("bal") || lower.startsWith("bal ")
                || lower.equals("worth") || lower.startsWith("worth ")
                || lower.equals("list") || lower.startsWith("list ")
                || lower.equals("shop") || lower.startsWith("shop ");
    }

    private boolean authorized(HttpExchange exchange) throws IOException {
        if (password.isEmpty()) {
            return true;
        }
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header != null && header.startsWith("Basic ")) {
            String decoded = new String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
            if (MessageDigest.isEqual(
                    decoded.getBytes(StandardCharsets.UTF_8),
                    (username + ":" + password).getBytes(StandardCharsets.UTF_8))) {
                return true;
            }
        }
        exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"Minecrafter\"");
        exchange.sendResponseHeaders(401, -1);
        exchange.close();
        return false;
    }

    private static boolean isGet(HttpExchange exchange) {
        return "GET".equalsIgnoreCase(exchange.getRequestMethod());
    }

    private static JsonObject readJson(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            String raw = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return new JsonObject();
            }
            return JsonParser.parseString(raw).getAsJsonObject();
        } catch (RuntimeException e) {
            return new JsonObject();
        }
    }

    private static String string(JsonObject json, String key) {
        return json.has(key) && !json.get(key).isJsonNull() ? json.get(key).getAsString().trim() : null;
    }

    private static JsonObject error(String message) {
        JsonObject json = new JsonObject();
        json.addProperty("ok", false);
        json.addProperty("error", message);
        return json;
    }

    private static void sendJson(HttpExchange exchange, int status, JsonObject json) throws IOException {
        send(exchange, status, "application/json; charset=utf-8",
                json.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static byte[] loadPage() throws IOException {
        try (InputStream input = WebDashboard.class.getResourceAsStream("/web/index.html")) {
            if (input == null) {
                throw new IOException("Dashboard-Seite fehlt im Jar.");
            }
            return input.readAllBytes();
        }
    }
}
