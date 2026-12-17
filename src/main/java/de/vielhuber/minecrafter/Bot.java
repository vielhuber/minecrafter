package de.vielhuber.minecrafter;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.geysermc.mcprotocollib.network.BuiltinFlags;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.event.session.ConnectedEvent;
import org.geysermc.mcprotocollib.network.event.session.DisconnectedEvent;
import org.geysermc.mcprotocollib.network.event.session.SessionAdapter;
import org.geysermc.mcprotocollib.network.factory.ClientNetworkSessionFactory;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.network.session.ClientNetworkSession;
import org.geysermc.mcprotocollib.protocol.MinecraftConstants;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.data.game.PlayerListEntry;
import org.geysermc.mcprotocollib.protocol.data.game.PlayerListEntryAction;
import org.geysermc.mcprotocollib.protocol.data.game.RegistryEntry;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponentTypes;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ClickItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ContainerActionType;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundStoreCookiePacket;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundTransferPacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.ClientboundRegistryDataPacket;
import org.geysermc.mcprotocollib.protocol.packet.cookie.clientbound.ClientboundCookieRequestPacket;
import org.geysermc.mcprotocollib.protocol.packet.cookie.serverbound.ServerboundCookieResponsePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundLoginPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundPlayerInfoRemovePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundPlayerInfoUpdatePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundRespawnPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundPlayerPositionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundSetExperiencePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundSetHealthPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundContainerClosePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundContainerSetContentPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundContainerSetSlotPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundOpenScreenPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundSetPlayerInventoryPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.level.ServerboundPlayerInputPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundContainerClickPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundContainerClosePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundRenameItemPacket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One connection attempt: connects, logs in, waits and disconnects on shutdown.
 *
 * Proxy servers move the client to a backend through a transfer packet. The
 * target is returned so the caller can connect there with a transfer handshake.
 */
public final class Bot {
    private static final Logger log = LoggerFactory.getLogger(Bot.class);
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final Pattern MONEY =
            Pattern.compile("(-?[0-9][0-9.,]*)\\s*(?:\\$|Dollar)|\\$\\s*(-?[0-9][0-9.,]*)");
    private static final Pattern NUMBER = Pattern.compile("-?[0-9][0-9.,]*");
    private static final Pattern BALANCE_HINT =
            Pattern.compile("(?i)(kontostand|guthaben|balance|vermögen|vermoegen)");
    private static final long WINDOW_SETTLE_MILLIS = 1200;

    private final Config config;
    private final Account account;
    private final StatusReporter status;
    private final BotMonitor monitor;
    private final MenuSession menu;
    private final Map<Key, byte[]> cookies;
    private final Endpoint endpoint;
    private final MoneyLog moneyLog;
    private final List<String> balanceLines = Collections.synchronizedList(new ArrayList<>());
    private volatile Transfer transfer;
    private volatile ClientNetworkSession session;
    private volatile long balanceCaptureUntil;
    private volatile int windowId = -1;
    private volatile int windowStateId;
    private volatile ItemStack[] windowItems;
    private volatile long windowRevision;
    private volatile int inventoryStateId;

    public Bot(Config config, Account account, StatusReporter status, BotMonitor monitor,
               MenuSession menu, Map<Key, byte[]> cookies, Endpoint endpoint, MoneyLog moneyLog) {
        this.config = config;
        this.account = account;
        this.status = status;
        this.monitor = monitor;
        this.menu = menu;
        this.cookies = cookies;
        this.endpoint = endpoint;
        this.moneyLog = moneyLog;
    }

    /**
     * Connect and block until the server disconnects, transfers or the shutdown flag is set.
     */
    public Transfer runOnce(BooleanSupplier stopping) throws InterruptedException {
        MinecraftProtocol protocol = new MinecraftProtocol(account.profile(), account.accessToken());
        ClientNetworkSession newSession = ClientNetworkSessionFactory.factory()
                .setAddress(endpoint.host(), endpoint.port())
                .setProtocol(protocol)
                .create();
        newSession.setFlag(MinecraftConstants.FOLLOW_TRANSFERS, false);
        if (endpoint.transferring()) {
            newSession.setFlag(BuiltinFlags.CLIENT_TRANSFERRING, true);
        }
        this.session = newSession;

        CountDownLatch disconnected = new CountDownLatch(1);
        report(BotState.CONNECTING);
        log.info("Verbinde mit {}:{} als {} ...", endpoint.host(), endpoint.port(), account.profile().getName());

        newSession.addListener(new SessionAdapter() {
            @Override
            public void connected(ConnectedEvent event) {
                log.info("Verbindung zu {}:{} hergestellt.", endpoint.host(), endpoint.port());
            }

            @Override
            public void packetReceived(Session session, Packet packet) {
                if (packet instanceof ClientboundRegistryDataPacket registry
                        && "minecraft:item".equals(registry.getRegistry().asString())) {
                    List<String> names = new ArrayList<>(registry.getEntries().size());
                    for (RegistryEntry entry : registry.getEntries()) {
                        names.add(entry.getId().asString());
                    }
                    monitor.itemNames(names);
                    return;
                }
                if (packet instanceof ClientboundStoreCookiePacket storeCookie) {
                    cookies.put(storeCookie.getKey(), storeCookie.getPayload());
                    return;
                }
                if (packet instanceof ClientboundCookieRequestPacket cookieRequest) {
                    session.send(new ServerboundCookieResponsePacket(
                            cookieRequest.getKey(), cookies.get(cookieRequest.getKey())));
                    return;
                }
                if (packet instanceof ClientboundTransferPacket transferPacket) {
                    transfer = new Transfer(transferPacket.getHost(), transferPacket.getPort());
                    log.info("Server leitet an {}:{} weiter.", transferPacket.getHost(), transferPacket.getPort());
                    session.disconnect("Transfer");
                    return;
                }
                if (packet instanceof ClientboundLoginPacket loginPacket) {
                    monitor.joined(loginPacket.getCommonPlayerSpawnInfo().getWorldName().asString());
                    report(BotState.ONLINE);
                    monitor.event("Auf dem Server eingeloggt");
                    log.info("Bot ist auf dem Server eingeloggt und wartet.");
                    teleport();
                    animate(newSession);
                    readCapital(newSession);
                    attachMenu(newSession);
                }
                if (packet instanceof ClientboundRespawnPacket respawnPacket) {
                    monitor.joined(respawnPacket.getCommonPlayerSpawnInfo().getWorldName().asString());
                }
                if (packet instanceof ClientboundOpenScreenPacket screen
                        && screen.getContainerId() != 0) {
                    windowId = screen.getContainerId();
                    windowStateId = 0;
                    windowItems = null;
                    windowRevision++;
                }
                if (packet instanceof ClientboundContainerSetContentPacket content
                        && content.getContainerId() != 0
                        && content.getContainerId() == windowId) {
                    windowStateId = content.getStateId();
                    windowItems = content.getItems().clone();
                    windowRevision++;
                    publishWindow(content.getContainerId());
                }
                if (packet instanceof ClientboundContainerSetSlotPacket slot
                        && slot.getContainerId() != 0
                        && slot.getContainerId() == windowId) {
                    windowStateId = slot.getStateId();
                    windowRevision++;
                    ItemStack[] current = windowItems;
                    if (current != null && slot.getSlot() < current.length) {
                        current[slot.getSlot()] = slot.getItem();
                        publishWindow(windowId);
                    }
                }
                if (packet instanceof ClientboundContainerClosePacket close
                        && close.getContainerId() == windowId) {
                    windowId = -1;
                    windowItems = null;
                    windowRevision++;
                }
                if (packet instanceof ClientboundContainerSetContentPacket content
                        && content.getContainerId() == 0) {
                    inventoryStateId = content.getStateId();
                    monitor.inventory(content.getItems());
                }
                if (packet instanceof ClientboundContainerSetSlotPacket slot
                        && slot.getContainerId() == 0) {
                    inventoryStateId = slot.getStateId();
                    monitor.inventorySlot(slot.getSlot(), slot.getItem());
                }
                if (packet instanceof ClientboundSetPlayerInventoryPacket playerSlot) {
                    monitor.inventorySlot(playerSlot.getSlot(), playerSlot.getContents());
                }
                if (packet instanceof ClientboundPlayerPositionPacket positionPacket) {
                    monitor.position(
                            positionPacket.getPosition().getX(),
                            positionPacket.getPosition().getY(),
                            positionPacket.getPosition().getZ());
                }
                if (packet instanceof ClientboundSetHealthPacket healthPacket) {
                    monitor.health(healthPacket.getHealth(), healthPacket.getFood());
                }
                if (packet instanceof ClientboundSetExperiencePacket experiencePacket) {
                    monitor.experience(experiencePacket.getLevel());
                }
                if (packet instanceof ClientboundSystemChatPacket chat && !chat.isOverlay()) {
                    String text = PLAIN.serialize(chat.getContent()).replaceAll("\u00a7.", "");
                    if (text.isBlank()) {
                        return;
                    }
                    log.info("[Chat] {}", text);
                    moneyLog.record(text.strip());
                    if (MoneyLog.isLogLine(text)) {
                        return;
                    }
                    monitor.chat(java.time.LocalTime.now().withNano(0) + "  " + text.strip());
                    if (text.contains("Dieser Spieler ist nicht online")) {
                        monitor.targetPresence(false);
                    } else if (text.contains("Teleportations-Anfrage gesendet")) {
                        monitor.targetPresence(true);
                    }
                    if (System.currentTimeMillis() < balanceCaptureUntil
                            && (MONEY.matcher(text).find() || BALANCE_HINT.matcher(text).find())) {
                        balanceLines.add(text.strip());
                    }
                }
                if (packet instanceof ClientboundPlayerInfoUpdatePacket update) {
                    for (PlayerListEntry entry : update.getEntries()) {
                        if (entry.getProfile() != null) {
                            monitor.playerJoined(entry.getProfileId(), entry.getProfile().getName());
                        }
                        if (update.getActions().contains(PlayerListEntryAction.UPDATE_LISTED)
                                && !entry.isListed()) {
                            monitor.playerLeft(entry.getProfileId());
                        }
                    }
                }
                if (packet instanceof ClientboundPlayerInfoRemovePacket remove) {
                    for (UUID id : remove.getProfileIds()) {
                        monitor.playerLeft(id);
                    }
                }
            }

            @Override
            public void disconnected(DisconnectedEvent event) {
                monitor.clearPlayers();
                log.info("Verbindung getrennt: {}", PLAIN.serialize(event.getReason()));
                if (event.getCause() != null) {
                    log.info("Ursache: {}", event.getCause().toString());
                }
                disconnected.countDown();
            }
        });

        newSession.connect(true);

        while (!disconnected.await(500, TimeUnit.MILLISECONDS)) {
            if (stopping.getAsBoolean()) {
                log.info("Stoppe Bot und verlasse den Server ...");
                newSession.disconnect("Bot wird gestoppt");
            }
        }

        menu.detached();
        this.session = null;
        return transfer;
    }

    public void disconnect() {
        ClientNetworkSession current = this.session;
        if (current != null && current.isConnected()) {
            current.disconnect("Bot wird gestoppt");
        }
    }

    private void report(BotState state) {
        status.report(state, account.profile().getName());
        monitor.state(state);
    }

    private void attachMenu(ClientNetworkSession current) {
        menu.attached(new MenuSession.Transport() {
            @Override
            public void command(String command) {
                current.send(new ServerboundChatCommandPacket(command));
            }

            @Override
            public void close(int containerId) {
                current.send(new ServerboundContainerClosePacket(containerId));
            }

            @Override
            public void click(int containerId, int stateId, int slot, boolean rightClick) {
                int liveState = containerId == windowId ? windowStateId : stateId;
                current.send(new ServerboundContainerClickPacket(
                        containerId, liveState, slot,
                        ContainerActionType.CLICK_ITEM,
                        rightClick ? ClickItemAction.RIGHT_CLICK : ClickItemAction.LEFT_CLICK,
                        null, new HashMap<>()));
            }

            @Override
            public void drop(int slot) {
                current.send(new ServerboundContainerClickPacket(
                        0, inventoryStateId, slot,
                        ContainerActionType.DROP_ITEM,
                        ClickItemAction.RIGHT_CLICK,
                        null, new HashMap<>()));
            }

            @Override
            public void rename(String name) {
                current.send(new ServerboundRenameItemPacket(name));
            }

            @Override
            public void chat(String message) {
                current.send(new ServerboundChatPacket(message, System.currentTimeMillis(),
                        ThreadLocalRandom.current().nextLong(), null, 0, new BitSet(20), 0));
            }

            @Override
            public void teleport() {
                String target = config.bot.teleport_to == null
                        ? "" : config.bot.teleport_to.trim().replaceFirst("^@", "");
                if (target.isEmpty()) {
                    return;
                }
                String command = config.bot.teleport_command == null
                        ? "" : config.bot.teleport_command.trim();
                current.send(new ServerboundChatCommandPacket(
                        command.isEmpty() ? target : command + " " + target));
                monitor.event("Teleport-Anfrage an " + target);
                log.info("Teleportiere zu {} ...", target);
            }

            @Override
            public boolean online() {
                return current.isConnected();
            }
        });
    }

    /**
     * Hand settled window contents to the menu session once updates stopped.
     */
    private void publishWindow(int containerId) {
        int stateId = windowStateId;
        long revision = windowRevision;
        CompletableFuture.delayedExecutor(WINDOW_SETTLE_MILLIS, TimeUnit.MILLISECONDS).execute(() -> {
            if (windowRevision != revision || windowItems == null || windowId != containerId) {
                return;
            }
            ItemStack[] items = windowItems.clone();
            List<GuiWindow.Item> captured = new ArrayList<>();
            for (int slot = 0; slot < items.length; slot++) {
                ItemStack stack = items[slot];
                if (stack == null || stack.getId() <= 0 || stack.getAmount() <= 0) {
                    continue;
                }
                String name = "";
                List<String> lore = List.of();
                var components = stack.getDataComponentsPatch();
                if (components != null) {
                    Component customName = components.get(DataComponentTypes.CUSTOM_NAME);
                    if (customName != null) {
                        name = PLAIN.serialize(customName).strip();
                    }
                    List<Component> lines = components.get(DataComponentTypes.LORE);
                    if (lines != null) {
                        List<String> text = new ArrayList<>(lines.size());
                        for (Component line : lines) {
                            text.add(PLAIN.serialize(line).strip());
                        }
                        lore = text;
                    }
                }
                captured.add(new GuiWindow.Item(slot, stack.getId(), stack.getAmount(), name, lore));
            }
            menu.offer(new MenuSession.Window(containerId, stateId, captured));
        });
    }

    /**
     * Ask the server for the balance and store balance plus inventory for the trading plan.
     */
    private void readCapital(ClientNetworkSession current) {
        String command = config.bot.balance_command == null ? "" : config.bot.balance_command.trim();
        if (command.isEmpty()) {
            return;
        }
        CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS).execute(() -> {
            if (!current.isConnected()) {
                return;
            }
            balanceLines.clear();
            balanceCaptureUntil = System.currentTimeMillis() + 5000;
            log.info("Frage Kontostand ab: /{}", command);
            current.send(new ServerboundChatCommandPacket(command));

            CompletableFuture.delayedExecutor(6, TimeUnit.SECONDS).execute(() -> {
                balanceCaptureUntil = 0;
                List<String> raw = List.copyOf(balanceLines);
                Long value = parseBalance(raw);
                if (value == null) {
                    log.warn("Kontostand konnte nicht gelesen werden. Antworten: {}", raw);
                    return;
                }
                monitor.balance(value, "$", raw);
                log.info("Kontostand: {}$", value);
                writeCapital(current);
            });
        });
    }

    /**
     * Read the balance synchronously for a trade decision.
     *
     * @return the parsed balance or null when the server did not answer
     */
    public Long refreshBalance() {
        ClientNetworkSession current = session;
        String command = config.bot.balance_command == null ? "" : config.bot.balance_command.trim();
        if (current == null || !current.isConnected() || command.isEmpty()) {
            return null;
        }
        balanceLines.clear();
        balanceCaptureUntil = System.currentTimeMillis() + 5000;
        current.send(new ServerboundChatCommandPacket(command));

        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            List<String> raw;
            synchronized (balanceLines) {
                raw = new ArrayList<>(balanceLines);
            }
            Long value = parseBalance(raw);
            if (value != null) {
                balanceCaptureUntil = 0;
                monitor.balance(value, "$", raw);
                return value;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        balanceCaptureUntil = 0;
        return null;
    }

    private void writeCapital(ClientNetworkSession current) {
        CompletableFuture.delayedExecutor(10, TimeUnit.SECONDS).execute(() -> {
            if (!current.isConnected()) {
                return;
            }
            Path path = Path.of("run", "capital.json");
            try {
                Files.createDirectories(path.getParent());
                Files.writeString(path, monitor.capital().toString(), StandardCharsets.UTF_8);
                log.info("Kontostand und Inventar in {} gespeichert.", path);
            } catch (IOException e) {
                log.warn("Startkapital konnte nicht gespeichert werden: {}", e.getMessage());
            }
        });
    }

    private static Long parseBalance(List<String> lines) {
        Long moneyFallback = null;
        Long numberFallback = null;
        for (String line : lines) {
            Matcher money = MONEY.matcher(line);
            if (BALANCE_HINT.matcher(line).find()) {
                if (money.find()) {
                    return amount(money);
                }
                Matcher number = NUMBER.matcher(line);
                if (number.find() && numberFallback == null) {
                    numberFallback = parseAmount(number.group());
                }
                continue;
            }
            if (moneyFallback == null && money.find()) {
                moneyFallback = amount(money);
            }
        }
        return moneyFallback != null ? moneyFallback : numberFallback;
    }

    private static long amount(Matcher money) {
        return parseAmount(money.group(1) == null ? money.group(2) : money.group(1));
    }

    /**
     * Parse German number formats such as 1.234,56 or 1,234,567.
     */
    private static long parseAmount(String raw) {
        String value = raw.replaceAll("[^0-9.,-]", "");
        if (value.isEmpty()) {
            return 0;
        }
        boolean hasDot = value.contains(".");
        boolean hasComma = value.contains(",");
        if (hasDot && hasComma) {
            value = value.replace(".", "").replace(",", ".");
        } else if (hasComma) {
            value = value.lastIndexOf(',') == value.indexOf(',')
                    ? value.replace(",", ".")
                    : value.replace(",", "");
        } else if (hasDot && value.matches(".*\\.\\d{3}$")) {
            value = value.replace(".", "");
        }
        try {
            return Math.round(Double.parseDouble(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Keep the bot visibly moving by toggling the sneak pose.
     */
    private void animate(ClientNetworkSession current) {
        Thread animation = new Thread(() -> {
            boolean sneaking = false;
            while (current.isConnected() && !Thread.currentThread().isInterrupted()) {
                sneaking = !sneaking;
                current.send(new ServerboundPlayerInputPacket(
                        false, false, false, false, false, sneaking, false));
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "sneak-animation");
        animation.setDaemon(true);
        animation.start();
    }

    /**
     * Run the configured teleport command once the world is loaded.
     */
    private void teleport() {
        String configured = config.bot.teleport_to == null ? "" : config.bot.teleport_to.trim();
        if (configured.isEmpty()) {
            return;
        }
        String target = configured.replaceFirst("^@", "");
        ClientNetworkSession current = this.session;

        CompletableFuture.delayedExecutor(3, TimeUnit.SECONDS).execute(() -> {
            if (current == null || !current.isConnected()) {
                return;
            }
            log.info("Teleportiere zu {} ...", target);
            monitor.event("Teleport-Anfrage an " + target);
            current.send(new ServerboundChatCommandPacket(config.bot.teleport_command + " " + target));
        });
    }

    public record Transfer(String host, int port) {
    }

    public record Endpoint(String host, int port, boolean transferring) {
    }
}
