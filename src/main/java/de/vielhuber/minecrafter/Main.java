package de.vielhuber.minecrafter;

import net.kyori.adventure.key.Key;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Entry point: loads config.yaml, logs in and keeps the bot connected.
 */
public final class Main {
    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private static volatile boolean stopping;
    private static volatile Bot bot;
    private static volatile StatusReporter status;
    private static volatile WebDashboard dashboard;
    private static volatile BotMonitor monitor;
    private static volatile MarketScanner scanner;
    private static volatile MarketReader reader;
    private static volatile MenuSession menu;
    private static volatile TradingService trading;
    private static volatile Autotrader trader;
    private static volatile Reporter reporter;
    private static volatile MoneyHistory history;
    private static volatile MoneyLog moneyLog;
    private static volatile ServerPing ping;

    public static void main(String[] args) {
        Runtime.getRuntime().addShutdownHook(new Thread(Main::requestStop, "shutdown"));
        int exitCode = 0;

        try {
            Config config = Config.load(Path.of("config.yaml"));
            monitor = new BotMonitor();
            monitor.loadNames(Path.of("run/item-names.json"));
            menu = new MenuSession();
            trading = new TradingService(menu, monitor);
            reporter = new Reporter(config, monitor, menu, Path.of("run", "autotrader.json"));
            trader = new Autotrader(config, monitor, trading, () -> bot, reporter);
            String webUrl = config.web.enabled
                    ? "http://" + config.web.host + ":" + config.web.port
                    : null;
            status = new StatusReporter(config.serverAddress(), webUrl);
            status.report(BotState.STARTING, config.bot.name);
            monitor.state(BotState.STARTING);
            moneyLog = new MoneyLog(menu);
            ping = new ServerPing(config.server.address, config.server.port, monitor);

            if (config.web.enabled) {
                try {
                    dashboard = new WebDashboard(monitor, menu, trading, trader, config,
                            config.serverAddress(), moneyLog);
                    dashboard.start();
                } catch (Exception e) {
                    log.warn("Live-Ansicht konnte nicht starten: {}", e.toString());
                }
            }

            trader.start();
            reporter.start();
            moneyLog.start();
            ping.start();
            history = new MoneyHistory(monitor, trader);
            history.start();

            if (config.market.enabled) {
                reader = new MarketReader(config.market, monitor, menu);
                reader.start();
                log.info("Marktleser aktiv ({} Begriffe, alle {} Minuten).",
                        config.market.watchlist.size(), config.market.scan_minutes);
                scanner = new MarketScanner(config.market, monitor);
                scanner.start();
            }

            log.info("Minecrafter startet (Minecraft {} / Protokoll {}).",
                    MinecraftCodec.CODEC.getMinecraftVersion(),
                    MinecraftCodec.CODEC.getProtocolVersion());

            Account account = config.mode() == Config.AuthMode.OFFLINE
                    ? new Account(new GameProfile(UUID.randomUUID(), config.bot.name), null)
                    : LoginService.create(config).account();
            log.info("Angemeldet als {}.", account.profile().getName());
            monitor.username(account.profile().getName());

            String host = config.server.address;
            int port = config.server.port;
            boolean transferring = false;
            Map<Key, byte[]> cookies = new ConcurrentHashMap<>();

            while (!stopping) {
                bot = new Bot(config, account, status, monitor, menu, cookies,
                        new Bot.Endpoint(host, port, transferring), moneyLog);
                Bot.Transfer transfer = null;
                try {
                    transfer = bot.runOnce(() -> stopping);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (RuntimeException e) {
                    log.warn("Verbindungsversuch fehlgeschlagen: {}", e.getMessage());
                    log.debug("Details", e);
                }
                bot = null;

                if (stopping) {
                    break;
                }

                if (transfer != null) {
                    host = transfer.host();
                    port = transfer.port();
                    transferring = true;
                    continue;
                }

                host = config.server.address;
                port = config.server.port;
                transferring = false;

                status.report(BotState.RECONNECTING, account.profile().getName());
                monitor.state(BotState.RECONNECTING);
                log.info("Nächster Verbindungsversuch in {} Sekunden.",
                        config.bot.reconnect_delay_seconds);
                if (!sleep(config.bot.reconnect_delay_seconds)) {
                    break;
                }
            }
        } catch (IllegalArgumentException e) {
            log.error("Ungültige Konfiguration: {}", e.getMessage());
            exitCode = 2;
        } catch (Exception e) {
            log.error("Start fehlgeschlagen: {}", e.toString());
            log.debug("Details", e);
            exitCode = 1;
        }

        StatusReporter currentStatus = status;
        if (currentStatus != null) {
            currentStatus.report(BotState.STOPPED, "");
        }
        BotMonitor currentMonitor = monitor;
        if (currentMonitor != null) {
            currentMonitor.state(BotState.STOPPED);
        }
        WebDashboard currentDashboard = dashboard;
        if (currentDashboard != null) {
            currentDashboard.stop();
        }
        Autotrader currentTrader = trader;
        if (currentTrader != null) {
            currentTrader.stop();
        }
        MarketScanner currentScanner = scanner;
        if (currentScanner != null) {
            currentScanner.stop();
        }
        MarketReader currentReader = reader;
        if (currentReader != null) {
            currentReader.stop();
        }
        log.info("Minecrafter wurde beendet.");
        System.exit(exitCode);
    }

    /**
     * Stop the bot once the process receives SIGTERM from ./minecrafter.sh stop.
     */
    private static void requestStop() {
        stopping = true;
        Bot current = bot;
        if (current != null) {
            current.disconnect();
        }
        StatusReporter currentStatus = status;
        if (currentStatus != null) {
            currentStatus.report(BotState.STOPPED, "");
        }
        BotMonitor currentMonitor = monitor;
        if (currentMonitor != null) {
            currentMonitor.state(BotState.STOPPED);
        }
        WebDashboard currentDashboard = dashboard;
        if (currentDashboard != null) {
            currentDashboard.stop();
        }
        Autotrader currentTrader = trader;
        if (currentTrader != null) {
            currentTrader.stop();
        }
    }

    private static boolean sleep(int seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (stopping) {
                return false;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }
}
