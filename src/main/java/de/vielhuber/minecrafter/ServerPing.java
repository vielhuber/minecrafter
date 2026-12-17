package de.vielhuber.minecrafter;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Asks the server's status endpoint how many players are online.
 *
 * The tab list cannot answer that: the proxy fills it with layout placeholders.
 */
public final class ServerPing {
    private static final Logger log = LoggerFactory.getLogger(ServerPing.class);
    private static final long INTERVAL_MILLIS = 60_000L;
    private static final int PROTOCOL_VERSION = 769;

    private final String host;
    private final int port;
    private final BotMonitor monitor;

    private volatile boolean running = true;
    private volatile boolean warned;
    private Thread worker;

    public ServerPing(String host, int port, BotMonitor monitor) {
        this.host = host;
        this.port = port;
        this.monitor = monitor;
    }

    public void start() {
        worker = new Thread(this::loop, "server-ping");
        worker.setDaemon(true);
        worker.start();
    }

    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
        }
    }

    private void loop() {
        while (running) {
            try {
                ping();
                warned = false;
            } catch (IOException | RuntimeException e) {
                if (!warned) {
                    warned = true;
                    log.warn("Spielerzahl nicht abrufbar: {}", e.toString());
                }
            }
            try {
                TimeUnit.MILLISECONDS.sleep(INTERVAL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void ping() throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 5_000);
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            writeHandshake(out);
            out.write(new byte[]{0x01, 0x00});
            out.flush();

            DataInputStream in = new DataInputStream(socket.getInputStream());
            readVarInt(in);
            readVarInt(in);
            int textLength = readVarInt(in);
            byte[] payload = new byte[textLength];
            in.readFully(payload);
            String json = new String(payload, StandardCharsets.UTF_8).trim();
            int start = json.indexOf('{');
            if (start > 0) {
                json = json.substring(start);
            }
            JsonObject status = JsonParser.parseString(json).getAsJsonObject();
            if (!status.has("players")) {
                return;
            }
            JsonObject players = status.getAsJsonObject("players");
            int online = players.has("online") ? players.get("online").getAsInt() : -1;
            int max = players.has("max") ? players.get("max").getAsInt() : -1;
            monitor.population(online, max);
        }
    }

    private void writeHandshake(OutputStream out) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeVarInt(body, 0x00);
        writeVarInt(body, PROTOCOL_VERSION);
        writeVarInt(body, host.length());
        body.write(host.getBytes(StandardCharsets.UTF_8));
        body.write((port >> 8) & 0xFF);
        body.write(port & 0xFF);
        writeVarInt(body, 0x01);
        writeVarInt(out, body.size());
        body.writeTo(out);
    }

    private static void writeVarInt(OutputStream out, int value) throws IOException {
        int current = value;
        while ((current & ~0x7F) != 0) {
            out.write((current & 0x7F) | 0x80);
            current >>>= 7;
        }
        out.write(current);
    }

    private static int readVarInt(DataInputStream in) throws IOException {
        int value = 0;
        int position = 0;
        while (true) {
            byte current = in.readByte();
            value |= (current & 0x7F) << position;
            if ((current & 0x80) == 0) {
                return value;
            }
            position += 7;
            if (position > 35) {
                throw new IOException("VarInt zu lang");
            }
        }
    }
}
