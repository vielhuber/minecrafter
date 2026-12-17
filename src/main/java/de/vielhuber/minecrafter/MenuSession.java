package de.vielhuber.minecrafter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Serializes access to server menus for reading and manual actions.
 *
 * Menu operations hold the lock from opening until the menu is closed, so the
 * market scanner and a manual click never mix their windows.
 */
public final class MenuSession {
    private static final Logger log = LoggerFactory.getLogger(MenuSession.class);
    private static final long WINDOW_TIMEOUT_MILLIS = 8000;
    private static final long SETTLE_MILLIS = 1200;

    private final BlockingQueue<Window> incoming = new LinkedBlockingQueue<>();
    private final ReentrantLock lock = new ReentrantLock(true);
    private volatile Transport transport;
    private volatile Window current;

    public void attached(Transport transport) {
        this.transport = transport;
        incoming.clear();
        current = null;
    }

    public void detached() {
        this.transport = null;
        incoming.clear();
        current = null;
    }

    public boolean online() {
        Transport currentTransport = transport;
        return currentTransport != null && currentTransport.online();
    }

    public void lock() throws InterruptedException {
        lock.lockInterruptibly();
    }

    public void unlock() {
        lock.unlock();
    }

    public void offer(Window window) {
        current = window;
        incoming.offer(window);
    }

    public Window current() {
        return current;
    }

    public void clear() {
        incoming.clear();
    }

    /**
     * Send a command and wait for the menu the server opens in response.
     */
    public Window open(String command) throws InterruptedException {
        Transport currentTransport = transport;
        if (currentTransport == null) {
            return null;
        }
        incoming.clear();
        current = null;
        currentTransport.command(command);
        log.info("Öffne Menü: /{}", command);
        return await(WINDOW_TIMEOUT_MILLIS);
    }

    /**
     * Wait for the next menu update after a click.
     */
    public Window await(long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            Window window = incoming.poll(250, TimeUnit.MILLISECONDS);
            if (window != null) {
                Thread.sleep(SETTLE_MILLIS);
                Window latest = current;
                return latest != null ? latest : window;
            }
        }
        return null;
    }

    public boolean click(Window window, int slot, boolean rightClick) {
        Transport currentTransport = transport;
        if (currentTransport == null || window == null) {
            return false;
        }
        currentTransport.click(window.containerId(), window.stateId(), slot, rightClick);
        return true;
    }

    public void close(Window window) {
        Transport currentTransport = transport;
        if (currentTransport == null || window == null) {
            return;
        }
        currentTransport.close(window.containerId());
        current = null;
    }

    /**
     * Throw one inventory stack on the ground. The slot belongs to container 0.
     */
    public boolean drop(int slot) {
        Transport currentTransport = transport;
        if (currentTransport == null) {
            return false;
        }
        currentTransport.drop(slot);
        return true;
    }

    public boolean rename(Window window, String name) {
        Transport currentTransport = transport;
        if (currentTransport == null || window == null) {
            return false;
        }
        currentTransport.rename(name);
        return true;
    }

    public boolean chat(String message) {
        Transport currentTransport = transport;
        if (currentTransport == null || !currentTransport.online()
                || message == null || message.isBlank()) {
            return false;
        }
        currentTransport.chat(message.strip());
        return true;
    }

    public boolean teleport() {
        Transport currentTransport = transport;
        if (currentTransport == null || !currentTransport.online()) {
            return false;
        }
        currentTransport.teleport();
        return true;
    }

    public boolean command(String command) {
        Transport currentTransport = transport;
        if (currentTransport == null) {
            return false;
        }
        currentTransport.command(command);
        return true;
    }

    /**
     * One server-side menu with all slots and the state id required for clicks.
     */
    public record Window(int containerId, int stateId, List<GuiWindow.Item> items) {

        public GuiWindow.Item item(int slot) {
            for (GuiWindow.Item item : items) {
                if (item.slot() == slot) {
                    return item;
                }
            }
            return null;
        }
    }

    /**
     * Sends commands, clicks and closes menus in the live bot session.
     */
    public interface Transport {
        void command(String command);

        void close(int containerId);

        void click(int containerId, int stateId, int slot, boolean rightClick);

        void drop(int slot);

        void rename(String name);

        void chat(String message);

        void teleport();

        boolean online();
    }
}
