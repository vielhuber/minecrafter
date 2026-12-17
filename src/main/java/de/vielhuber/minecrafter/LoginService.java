package de.vielhuber.minecrafter;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.lenni0451.commons.httpclient.HttpClient;
import net.raphimc.minecraftauth.MinecraftAuth;
import net.raphimc.minecraftauth.java.JavaAuthManager;
import net.raphimc.minecraftauth.java.model.MinecraftProfile;
import net.raphimc.minecraftauth.msa.model.MsaCredentials;
import net.raphimc.minecraftauth.msa.model.MsaDeviceCode;
import net.raphimc.minecraftauth.msa.service.impl.CredentialsMsaAuthService;
import net.raphimc.minecraftauth.msa.service.impl.DeviceCodeMsaAuthService;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.function.Consumer;

/**
 * Performs the Microsoft login and keeps the account tokens alive.
 *
 * The first Microsoft login uses the device code flow, so multi-factor
 * authentication stays possible. The resulting tokens are cached in
 * auth.json and refreshed automatically.
 */
public final class LoginService {
    private static final Logger log = LoggerFactory.getLogger(LoginService.class);

    private final JavaAuthManager authManager;
    private final Path cacheFile;

    private LoginService(JavaAuthManager authManager, Path cacheFile) {
        this.authManager = authManager;
        this.cacheFile = cacheFile;
        this.authManager.getChangeListeners().add(this::save);
    }

    public static LoginService create(Config config) throws Exception {
        HttpClient httpClient = MinecraftAuth.createHttpClient("minecrafter/1.0");
        Path cacheFile = Path.of(config.auth.cache).toAbsolutePath();

        if (Files.isRegularFile(cacheFile)) {
            log.info("Nutze gespeicherte Microsoft-Anmeldung aus {}", cacheFile);
            JsonObject json = JsonParser.parseString(Files.readString(cacheFile, StandardCharsets.UTF_8)).getAsJsonObject();
            return new LoginService(JavaAuthManager.fromJson(httpClient, json), cacheFile);
        }

        JavaAuthManager authManager = config.auth.password == null || config.auth.password.isBlank()
                ? loginWithDeviceCode(httpClient, config.auth.email)
                : loginWithPasswordOrDeviceCode(httpClient, config.auth.email, config.auth.password);

        LoginService service = new LoginService(authManager, cacheFile);
        service.save();
        return service;
    }

    private static JavaAuthManager loginWithDeviceCode(HttpClient httpClient, String email) throws Exception {
        log.info("Microsoft-Login für {} erforderlich.", email);
        Consumer<MsaDeviceCode> printInstructions = deviceCode -> log.info("""
                Öffne {} im Browser und gib den Code {} ein.
                Direktlink: {}
                Der Login läuft nach spätestens fünf Minuten ab.""",
                deviceCode.getVerificationUri(),
                deviceCode.getUserCode(),
                deviceCode.getDirectVerificationUri());

        return JavaAuthManager.create(httpClient)
                .login(DeviceCodeMsaAuthService::new, printInstructions);
    }

    private static JavaAuthManager loginWithPasswordOrDeviceCode(HttpClient httpClient, String email, String password) throws Exception {
        try {
            log.info("Microsoft-Login für {} mit hinterlegtem Passwort.", email);
            return JavaAuthManager.create(httpClient)
                    .login(CredentialsMsaAuthService::new, new MsaCredentials(email, password));
        } catch (Exception e) {
            log.warn("Passwort-Login nicht möglich: {}", e.getMessage());
            log.warn("Microsoft blockiert Passwort-Logins meist bei aktiver Zwei-Faktor-Authentifizierung. Wechsle auf den Gerätecode-Login.");
            return loginWithDeviceCode(httpClient, email);
        }
    }

    /**
     * Provide a ready-to-use profile and access token, refreshing expired tokens.
     */
    public Account account() throws IOException {
        MinecraftProfile profile = authManager.getMinecraftProfile().getUpToDate();
        String token = authManager.getMinecraftToken().getUpToDate().getToken();
        return new Account(new GameProfile(profile.getId(), profile.getName()), token);
    }

    private synchronized void save() {
        try {
            Path parent = cacheFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temporary = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
            Files.writeString(temporary, JavaAuthManager.toJson(authManager).toString(), StandardCharsets.UTF_8);
            Files.move(temporary, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            try {
                Files.setPosixFilePermissions(cacheFile, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystems keep their default permissions.
            }
        } catch (IOException e) {
            log.warn("Microsoft-Anmeldung konnte nicht gespeichert werden: {}", e.getMessage());
        }
    }
}
