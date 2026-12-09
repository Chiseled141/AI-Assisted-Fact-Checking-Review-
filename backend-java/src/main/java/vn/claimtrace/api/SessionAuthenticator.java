package vn.claimtrace.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class SessionAuthenticator {
    private final JdbcClient db;
    private final String cookieName;

    SessionAuthenticator(JdbcClient db, @Value("${claimtrace.session-cookie-name}") String cookieName) {
        this.db = db;
        this.cookieName = cookieName;
    }

    public String requireUser(HttpServletRequest request) {
        String user = optionalUser(request);
        if (user == null) {
            throw ApiProblem.unauthorized();
        }
        return user;
    }

    public String optionalUser(HttpServletRequest request) {
        String token = token(request);
        return token == null ? null : db.sql("""
            select user_id from user_sessions
            where token_hash = :hash and expires_at > current_timestamp
            """).param("hash", hashToken(token)).query(String.class).optional().orElse(null);
    }

    public String token(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (cookieName.equals(cookie.getName()) && !cookie.getValue().isEmpty()) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }

    public static String hashToken(String token) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
