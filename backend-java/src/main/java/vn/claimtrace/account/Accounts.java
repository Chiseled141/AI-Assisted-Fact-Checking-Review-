package vn.claimtrace.account;

import java.security.SecureRandom;
import java.sql.Types;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.api.ApiInput;
import vn.claimtrace.api.ApiProblem;
import vn.claimtrace.api.SessionAuthenticator;
import vn.claimtrace.pipeline.Providers;

@Service
class Accounts {
    private static final String USERNAME = "Use 3 to 32 letters, numbers, dots, dashes or underscores.";
    private static final String PASSWORD = "Use a password of 8 to 128 characters.";
    private static final String RATE_LIMIT = "Too many attempts. Please try again later.";
    private static final String FIELDS = """
        id, username, password_hash, avatar, preferred_source_language, preferred_search_model_id,
        search_instructions, search_options, api_provider
        """;
    private static final long HOUR = Duration.ofHours(1).toNanos();

    private final JdbcClient db;
    private final JsonMapper json;
    private final Providers providers;
    private final ProviderKeys keys;
    private final String cookieName;
    private final Duration sessionDuration;
    private final boolean secureCookie;
    private final int attemptLimit;
    private final Map<String, ArrayDeque<Long>> failures = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final Argon2PasswordEncoder passwords = new Argon2PasswordEncoder(16, 32, 4, 65536, 3);
    private final String dummy = passwords.encode("not an actual user's password");

    record Session(ObjectNode account, ResponseCookie cookie) {}
    private record User(String id, String username, String password, String avatar, String language, String searchModel,
                        String instructions, JsonNode searchOptions, ProviderKeys.Config provider) {}

    Accounts(JdbcClient db, JsonMapper json, Providers providers, ProviderKeys keys,
             @Value("${claimtrace.session-cookie-name}") String cookieName,
             @Value("${claimtrace.session-days}") int sessionDays,
             @Value("${claimtrace.session-cookie-secure}") boolean secureCookie,
             @Value("${claimtrace.max-login-attempts}") int attemptLimit) {
        this.db = db;
        this.json = json;
        this.providers = providers;
        this.keys = keys;
        this.cookieName = cookieName;
        this.sessionDuration = Duration.ofDays(sessionDays);
        this.secureCookie = secureCookie;
        this.attemptLimit = attemptLimit;
    }

    @Transactional
    Session register(JsonNode input, String address) {
        checkAttempts(address);
        String username = normalizeUsername(ApiInput.text(input.path("username"), 256, USERNAME));
        String password = newPassword(input.path("password"), ApiInput.field(input, "passwordConfirmation", "password_confirmation"));
        var inserted = db.sql("""
            insert into users (id, username, password_hash, created_at)
            values (:id, :name, :password, now())
            on conflict (username) do nothing returning id
            """).param("id", ApiInput.id("usr")).param("name", username).param("password", passwords.encode(password))
            .query(String.class).optional();
        if (inserted.isEmpty()) {
            failed(address);
            throw usernameTaken();
        }
        return establish(read(inserted.get(), false));
    }

    @Transactional
    Session login(JsonNode input, String address) {
        checkAttempts(address);
        String invalid = "Wrong username or password.";
        String name = ApiInput.text(input.path("username"), 256, invalid).strip().toLowerCase(Locale.ROOT);
        String password = ApiInput.text(input.path("password"), 1024, invalid);
        var user = by("username", name, true);
        if (!passwords.matches(password, user == null ? dummy : user.password()) || user == null) {
            failed(address);
            throw new ApiProblem(HttpStatus.UNAUTHORIZED, invalid);
        }
        return establish(user);
    }

    @Transactional
    Session changePassword(String id, JsonNode input, String address) {
        checkAttempts(address);
        String fresh = newPassword(ApiInput.field(input, "newPassword", "new_password"),
            ApiInput.field(input, "passwordConfirmation", "password_confirmation"));
        String current = ApiInput.text(ApiInput.field(input, "currentPassword", "current_password"), 1024,
            "The current password is incorrect.");
        var user = read(id, true);
        if (!passwords.matches(current, user.password())) {
            failed(address);
            throw ApiInput.invalid("The current password is incorrect.");
        }
        db.sql("update users set password_hash = :hash where id = :id").param("hash", passwords.encode(fresh)).param("id", id).update();
        db.sql("delete from user_sessions where user_id = :id").param("id", id).update();
        return establish(user);
    }

    ResponseCookie logout(String token) {
        if (token != null) {
            db.sql("delete from user_sessions where token_hash = :hash").param("hash", SessionAuthenticator.hashToken(token)).update();
        }
        return cookie("", Duration.ZERO);
    }

    ObjectNode me(String id) {
        return output(read(id, false), null);
    }

    @Transactional
    ObjectNode patch(String id, JsonNode input) {
        if (!input.isObject()) {
            throw ApiInput.invalid("Enter valid account settings.");
        }
        read(id, true);
        var settings = new LinkedHashMap<String, String>();
        var name = input.path("username");
        if (!name.isMissingNode() && !name.isNull()) {
            settings.put("username", normalizeUsername(ApiInput.text(name, 256, USERNAME)));
        }
        var picture = input.path("avatar");
        if (!picture.isMissingNode()) {
            settings.put("avatar", picture.isNull() ? null
                : Avatar.thumbnail(ApiInput.text(picture, 4 * ((Avatar.MAX_BYTES + 2) / 3), Avatar.INVALID)));
        }
        var language = ApiInput.field(input, "preferredSourceLanguage", "preferred_source_language");
        if (!language.isMissingNode() && !language.isNull()) {
            String value = ApiInput.text(language, 2, "Choose a source language.");
            if (!value.equals("en") && !value.equals("vi")) {
                throw ApiInput.invalid("Choose a source language.");
            }
            settings.put("preferred_source_language", value);
        }
        var model = ApiInput.field(input, "preferredSearchModelId", "preferred_search_model_id");
        if (!model.isMissingNode()) {
            String value = model.asString(null);
            if (!model.isNull() && !providers.knownJudge(value)) {
                throw ApiInput.invalid("Choose a search model from the list.");
            }
            settings.put("preferred_search_model_id", value);
        }
        var instructions = ApiInput.field(input, "searchInstructions", "search_instructions");
        if (!instructions.isMissingNode()) {
            String text = instructions.isNull() ? "" : ApiInput.text(instructions, 500, "Keep search instructions within 500 characters.").strip();
            settings.put("search_instructions", text.isEmpty() ? null : text);
        }
        var search = ApiInput.field(input, "searchOptions", "search_options");
        if (!search.isMissingNode()) {
            if (!search.isNull() && !search.isObject()) {
                throw ApiInput.invalid("Enter valid search settings.");
            }
            var normalized = AccountOptions.normalize(search, json);
            settings.put("search_options", normalized.isEmpty() ? null : normalized.toString());
        }

        var providerInput = ApiInput.field(input, "apiProvider", "api_provider");
        var keyInput = ApiInput.field(input, "apiKey", "api_key");
        var provider = ProviderKeys.Config.from(providerInput);
        String key = keyInput.isMissingNode() || keyInput.isNull() ? null : ApiInput.text(keyInput, 4096, "Enter a valid API key.").strip();
        if (provider != null) {
            PublicEndpoint.validate(provider.baseUrl());
            if ((key == null || key.isEmpty()) && keys.find(id, provider.baseUrl()) == null) {
                throw ApiInput.invalid("Enter an API key for this endpoint.");
            }
            if (key != null && key.chars().anyMatch(c -> c < 33 || c > 126)) {
                throw ApiInput.invalid("Enter a valid API key.");
            }
        } else if (key != null) {
            throw ApiInput.invalid("Choose a custom API endpoint before entering a key.");
        }
        if (!providerInput.isMissingNode()) {
            settings.put("api_provider", provider == null ? null : provider.stored(json).toString());
        }

        update(id, settings);
        if (!providerInput.isMissingNode()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    if (provider == null) {
                        keys.forget(id);
                    } else if (key != null && !key.isEmpty()) {
                        keys.store(id, provider, key);
                    }
                }
            });
        }
        return output(read(id, false), !providerInput.isMissingNode() && provider == null ? Boolean.FALSE
            : key != null && !key.isEmpty() ? Boolean.TRUE : null);
    }

    private void update(String id, Map<String, String> settings) {
        if (settings.isEmpty()) {
            return;
        }
        var updates = settings.keySet().stream().map(name -> name + " = "
            + (name.equals("search_options") || name.equals("api_provider") ? "cast(:" + name + " as json)" : ":" + name)).toList();
        var statement = db.sql("update users set " + String.join(", ", updates) + " where id = :id").param("id", id);
        settings.forEach((name, value) -> statement.param(name, value, Types.VARCHAR));
        try {
            statement.update();
        } catch (DuplicateKeyException duplicate) {
            throw usernameTaken();
        }
    }

    private User by(String key, String value, boolean lock) {
        return db.sql("select " + FIELDS + " from users where " + key + " = :value" + (lock ? " for update" : ""))
            .param("value", value).query((row, index) -> new User(row.getString("id"), row.getString("username"),
                row.getString("password_hash"), row.getString("avatar"), row.getString("preferred_source_language"),
                row.getString("preferred_search_model_id"), row.getString("search_instructions"),
                ApiInput.readNullable(json, row.getString("search_options")),
                ProviderKeys.Config.from(ApiInput.readNullable(json, row.getString("api_provider")))))
            .optional().orElse(null);
    }

    private User read(String id, boolean lock) {
        User user = by("id", id, lock);
        if (user == null) {
            throw ApiProblem.unauthorized();
        }
        return user;
    }

    private ObjectNode output(User user, Boolean hasKey) {
        var result = json.createObjectNode().put("id", user.id()).put("username", user.username()).put("avatar", user.avatar())
            .put("preferredSourceLanguage", user.language()).put("preferredSearchModelId", user.searchModel())
            .put("searchInstructions", user.instructions());
        result.set("searchOptions", AccountOptions.publicOptions(user.searchOptions(), json));
        result.set("apiProvider", json.valueToTree(user.provider()));
        result.put("hasApiKey", hasKey != null ? hasKey : user.provider() != null && keys.find(user.id(), user.provider().baseUrl()) != null);
        return result;
    }

    private Session establish(User user) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.sql("delete from user_sessions where user_id = :user and expires_at <= now()").param("user", user.id()).update();
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        db.sql("""
            insert into user_sessions (id, user_id, token_hash, created_at, expires_at)
            values (:id, :user, :hash, :created, :expires)
            """).param("id", ApiInput.id("ses")).param("user", user.id()).param("hash", SessionAuthenticator.hashToken(token))
            .param("created", now).param("expires", now.plus(sessionDuration)).update();
        return new Session(output(user, null), cookie(token, sessionDuration));
    }

    private ResponseCookie cookie(String token, Duration age) {
        return ResponseCookie.from(cookieName, token).httpOnly(true).secure(secureCookie).sameSite("Lax").path("/").maxAge(age).build();
    }

    private synchronized void checkAttempts(String address) {
        var attempts = failures.get(address);
        if (attemptLimit > 0 && attempts != null) {
            long now = System.nanoTime();
            while (!attempts.isEmpty() && now - attempts.peekFirst() >= HOUR) {
                attempts.removeFirst();
            }
            if (attempts.size() >= attemptLimit) {
                throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, RATE_LIMIT);
            }
        }
    }

    private synchronized void failed(String address) {
        if (attemptLimit > 0) {
            long now = System.nanoTime();
            failures.entrySet().removeIf(entry -> entry.getValue().isEmpty() || now - entry.getValue().peekLast() >= HOUR);
            var attempts = failures.computeIfAbsent(address, ignored -> new ArrayDeque<>());
            if (attempts.size() >= attemptLimit) {
                attempts.removeFirst();
            }
            attempts.addLast(now);
        }
    }

    private static String normalizeUsername(String value) {
        String username = value.strip().toLowerCase(Locale.ROOT);
        if (!username.matches("[a-z0-9._-]{3,32}")) {
            throw ApiInput.invalid(USERNAME);
        }
        return username;
    }

    private static String newPassword(JsonNode node, JsonNode confirmation) {
        String value = ApiInput.text(node, 128, PASSWORD);
        if (ApiInput.length(value) < 8) {
            throw ApiInput.invalid(PASSWORD);
        }
        if (!confirmation.isString() || !value.equals(confirmation.asString())) {
            throw ApiInput.invalid("The passwords do not match.");
        }
        return value;
    }

    private static ApiProblem usernameTaken() {
        return new ApiProblem(HttpStatus.CONFLICT, "That username is taken.");
    }
}
