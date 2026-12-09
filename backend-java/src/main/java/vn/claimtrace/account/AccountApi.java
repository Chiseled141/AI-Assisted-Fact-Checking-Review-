package vn.claimtrace.account;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.api.SessionAuthenticator;

@RestController
@RequestMapping("/api/auth")
class AccountApi {
    private final Accounts accounts;
    private final SessionAuthenticator auth;

    AccountApi(Accounts accounts, SessionAuthenticator auth) {
        this.accounts = accounts;
        this.auth = auth;
    }

    @PostMapping("/register")
    ResponseEntity<ObjectNode> register(@RequestBody JsonNode body, HttpServletRequest request) {
        return signedIn(accounts.register(body, request.getRemoteAddr()), HttpStatus.CREATED);
    }

    @PostMapping("/login")
    ResponseEntity<ObjectNode> login(@RequestBody JsonNode body, HttpServletRequest request) {
        return signedIn(accounts.login(body, request.getRemoteAddr()), HttpStatus.OK);
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(HttpServletRequest request) {
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, accounts.logout(auth.token(request)).toString()).build();
    }

    @GetMapping("/me")
    ObjectNode me(HttpServletRequest request) {
        return accounts.me(auth.requireUser(request));
    }

    @PatchMapping("/me")
    ObjectNode patch(@RequestBody JsonNode body, HttpServletRequest request) {
        return accounts.patch(auth.requireUser(request), body);
    }

    @PostMapping("/me/password")
    ResponseEntity<ObjectNode> password(@RequestBody JsonNode body, HttpServletRequest request) {
        return signedIn(accounts.changePassword(auth.requireUser(request), body, request.getRemoteAddr()), HttpStatus.OK);
    }

    private static ResponseEntity<ObjectNode> signedIn(Accounts.Session session, HttpStatus status) {
        return ResponseEntity.status(status).header(HttpHeaders.SET_COOKIE, session.cookie().toString()).body(session.account());
    }
}
