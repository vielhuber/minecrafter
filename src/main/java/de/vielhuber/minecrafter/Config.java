package de.vielhuber.minecrafter;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Typed representation of config.yaml.
 */
public final class Config {
    public Server server = new Server();
    public Auth auth = new Auth();
    public Bot bot = new Bot();
    public Web web = new Web();
    public Market market = new Market();
    public Trader trader = new Trader();
    public Notify notify = new Notify();

    public static final class Server {
        public String address = "";
        public int port = 25565;
    }

    public static final class Auth {
        public String mode = "microsoft";
        public String email = "";
        public String password = "";
        public String cache = "auth.json";
    }

    public static final class Bot {
        public String name = "Minecrafter";
        public int reconnect_delay_seconds = 15;
        public String teleport_to = "";
        public String teleport_command = "tp";
        public String balance_command = "bal";
        public String dm_command = "msg";
    }

    public static final class Market {
        public boolean enabled = true;
        public String url = "";
        public String snapshot = "run/market.json";
        public int refresh_seconds = 120;
        public int scan_minutes = 10;
        public int scan_batch = 40;
        public List<String> watchlist = new ArrayList<>(List.of("totem"));
    }

    public static final class Trader {
        public boolean enabled = false;
        public int interval_seconds = 120;
        public int reserve = 50;
        public double max_cost_share = 0.75;
        public long max_trade = 100_000;
        public double max_trade_share = 0.05;
        public double min_margin = 0.15;
        public double order_fallback_hours = 6;
    }

    public static final class Notify {
        public boolean enabled = true;
        public int interval_minutes = 30;
    }

    public static final class Web {
        public boolean enabled = true;
        public String host = "127.0.0.1";
        public int port = 8095;
        public String username = "admin";
        public String password = "";
    }

    /**
     * Read and validate the configuration file.
     */
    public static Config load(Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            throw new IOException("Konfigurationsdatei fehlt: " + path.toAbsolutePath()
                    + " (Vorlage: config.example.yaml)");
        }

        try (Reader reader = Files.newBufferedReader(path)) {
            Config config = new Yaml().loadAs(reader, Config.class);
            if (config == null) {
                throw new IOException("Konfigurationsdatei ist leer: " + path.toAbsolutePath());
            }
            if (config.server == null) {
                config.server = new Server();
            }
            if (config.auth == null) {
                config.auth = new Auth();
            }
            if (config.bot == null) {
                config.bot = new Bot();
            }
            if (config.web == null) {
                config.web = new Web();
            }
            if (config.market == null) {
                config.market = new Market();
            }
            if (config.trader == null) {
                config.trader = new Trader();
            }
            config.validate();
            return config;
        }
    }

    private void validate() {
        if (server == null || server.address == null || server.address.isBlank()) {
            throw new IllegalArgumentException("server.address muss in config.yaml gesetzt sein.");
        }
        if (server.port <= 0 || server.port > 65535) {
            throw new IllegalArgumentException("server.port muss zwischen 1 und 65535 liegen.");
        }
        if (mode() == AuthMode.OFFLINE && (bot.name == null || !bot.name.matches("[A-Za-z0-9_]{3,16}"))) {
            throw new IllegalArgumentException("bot.name muss im Offline-Modus 3 bis 16 gültige Zeichen enthalten.");
        }
        if (mode() == AuthMode.MICROSOFT && (auth.email == null || auth.email.isBlank())) {
            throw new IllegalArgumentException("auth.email muss für den Microsoft-Login gesetzt sein.");
        }
        if (auth.cache == null || auth.cache.isBlank()) {
            throw new IllegalArgumentException("auth.cache muss einen Dateinamen für die Tokens enthalten.");
        }
        if (trader.interval_seconds < 30) {
            throw new IllegalArgumentException("trader.interval_seconds muss mindestens 30 sein.");
        }
        if (trader.reserve < 0 || trader.reserve > 100000) {
            throw new IllegalArgumentException("trader.reserve muss zwischen 0 und 100000 liegen.");
        }
        if (trader.max_cost_share <= 0 || trader.max_cost_share > 1) {
            throw new IllegalArgumentException("trader.max_cost_share muss zwischen 0 und 1 liegen.");
        }
        if (trader.order_fallback_hours <= 0) {
            throw new IllegalArgumentException("trader.order_fallback_hours muss größer als 0 sein.");
        }
        if (trader.min_margin <= 0 || trader.min_margin >= 10) {
            throw new IllegalArgumentException("trader.min_margin muss zwischen 0 und 10 liegen.");
        }
        if (web.enabled) {
            if (web.host == null || web.host.isBlank()) {
                throw new IllegalArgumentException("web.host muss gesetzt sein.");
            }
            if (web.port <= 0 || web.port > 65535) {
                throw new IllegalArgumentException("web.port muss zwischen 1 und 65535 liegen.");
            }
            boolean loopback = "127.0.0.1".equals(web.host) || "localhost".equals(web.host) || "::1".equals(web.host);
            if (!loopback && (web.password == null || web.password.isBlank())) {
                throw new IllegalArgumentException("web.password muss gesetzt sein, wenn web.host nicht lokal ist.");
            }
            if (web.password != null && !web.password.isBlank()
                    && (web.username == null || web.username.isBlank())) {
                throw new IllegalArgumentException("web.username muss gesetzt sein, wenn web.password gesetzt ist.");
            }
        }
        if (bot.reconnect_delay_seconds < 0) {
            throw new IllegalArgumentException("bot.reconnect_delay_seconds darf nicht negativ sein.");
        }
        if (bot.teleport_to != null && !bot.teleport_to.isBlank()
                && !bot.teleport_to.matches("@?[A-Za-z0-9_]{1,16}")) {
            throw new IllegalArgumentException("bot.teleport_to muss ein Spielername sein.");
        }
        if (bot.teleport_command == null || !bot.teleport_command.matches("[A-Za-z0-9_]{1,32}")) {
            throw new IllegalArgumentException("bot.teleport_command muss ein Befehlsname sein.");
        }
        if (bot.dm_command == null || !bot.dm_command.matches("[A-Za-z0-9_]{1,32}")) {
            throw new IllegalArgumentException("bot.dm_command muss ein Befehlsname sein.");
        }
        if (bot.balance_command != null && !bot.balance_command.isBlank()
                && !bot.balance_command.matches("[A-Za-z0-9_]{1,32}")) {
            throw new IllegalArgumentException("bot.balance_command muss ein Befehlsname sein.");
        }
        if (market.enabled) {
            if (market.refresh_seconds < 10) {
                throw new IllegalArgumentException("market.refresh_seconds muss mindestens 10 sein.");
            }
            if (market.snapshot == null || market.snapshot.isBlank()) {
                throw new IllegalArgumentException("market.snapshot muss einen Dateinamen enthalten.");
            }
            if (market.scan_minutes < 1) {
                throw new IllegalArgumentException("market.scan_minutes muss mindestens 1 sein.");
            }
            if (market.watchlist == null) {
                market.watchlist = new ArrayList<>();
            }
            for (String term : market.watchlist) {
                if (term == null || term.isBlank()) {
                    throw new IllegalArgumentException("market.watchlist darf keine leeren Einträge enthalten.");
                }
            }
        }
    }

    public AuthMode mode() {
        String value = auth.mode == null ? "microsoft" : auth.mode.trim().toLowerCase();
        return switch (value) {
            case "microsoft", "online" -> AuthMode.MICROSOFT;
            case "offline" -> AuthMode.OFFLINE;
            default -> throw new IllegalArgumentException(
                    "auth.mode muss \"microsoft\" oder \"offline\" sein, gefunden: " + auth.mode);
        };
    }

    public String serverAddress() {
        return server.address + ":" + server.port;
    }

    public enum AuthMode {
        MICROSOFT,
        OFFLINE
    }
}
