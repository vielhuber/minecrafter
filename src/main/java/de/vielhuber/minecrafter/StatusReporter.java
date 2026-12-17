package de.vielhuber.minecrafter;

import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Writes the current bot state to run/status.json for the CLI.
 */
public final class StatusReporter {
    private static final Logger log = LoggerFactory.getLogger(StatusReporter.class);
    private static final Path FILE = Path.of("run", "status.json");

    private final String server;
    private final String webUrl;
    private String username = "";

    public StatusReporter(String server, String webUrl) {
        this.server = server;
        this.webUrl = webUrl;
    }

    public synchronized void report(BotState state, String username) {
        if (username != null && !username.isBlank()) {
            this.username = username;
        }

        JsonObject json = new JsonObject();
        json.addProperty("state", state.name());
        json.addProperty("server", server);
        json.addProperty("username", this.username);
        if (webUrl != null) {
            json.addProperty("web", webUrl);
        }
        json.addProperty("pid", ProcessHandle.current().pid());
        json.addProperty("updated_at", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));

        try {
            Path parent = FILE.toAbsolutePath().getParent();
            Files.createDirectories(parent);
            Path temporary = parent.resolve(FILE.getFileName() + ".tmp");
            Files.writeString(temporary, json.toString(), StandardCharsets.UTF_8);
            Files.move(temporary, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warn("Statusdatei konnte nicht geschrieben werden: {}", e.getMessage());
        }
    }
}
