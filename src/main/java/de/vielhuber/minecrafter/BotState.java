package de.vielhuber.minecrafter;

/**
 * Lifecycle states reported to ./minecrafter.sh status.
 */
public enum BotState {
    STARTING,
    CONNECTING,
    ONLINE,
    RECONNECTING,
    STOPPED
}
