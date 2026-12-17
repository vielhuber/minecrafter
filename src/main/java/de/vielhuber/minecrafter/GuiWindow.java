package de.vielhuber.minecrafter;

import java.util.List;

/**
 * Settled contents of a server-side window such as the auction house.
 */
public record GuiWindow(int containerId, List<Item> items) {

    /**
     * One stack of a window including its rendered name and lore.
     */
    public record Item(int slot, int itemId, int amount, String name, List<String> lore) {
    }
}
