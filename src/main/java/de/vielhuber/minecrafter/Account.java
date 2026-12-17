package de.vielhuber.minecrafter;

import org.geysermc.mcprotocollib.auth.GameProfile;

/**
 * Login data required to join a Minecraft server.
 */
public record Account(GameProfile profile, String accessToken) {
}
