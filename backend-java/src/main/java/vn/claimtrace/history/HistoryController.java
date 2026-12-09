package vn.claimtrace.history;

import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.api.ApiProblem;
import vn.claimtrace.api.SessionAuthenticator;

@RestController
@RequestMapping("/api")
class HistoryController {
    private final SessionAuthenticator auth;
    private final HistoryService history;

    HistoryController(SessionAuthenticator auth, HistoryService history) {
        this.auth = auth;
        this.history = history;
    }

    @GetMapping("/checks")
    HistoryService.CheckPage list(
        @RequestParam(defaultValue = "") String query,
        @RequestParam(defaultValue = "all") String status,
        @RequestParam(required = false) String page,
        @RequestParam(required = false) String pageSize,
        HttpServletRequest request
    ) {
        String userId = auth.requireUser(request);
        return history.list(userId, query, status,
            pageArgument("page", page, 1, Long.MAX_VALUE),
            (int) pageArgument("pageSize", pageSize, 10, 100));
    }

    @GetMapping("/check/{checkId}")
    ObjectNode detail(@PathVariable String checkId, HttpServletRequest request) {
        return history.detail(auth.requireUser(request), checkId);
    }

    @GetMapping("/claims/{claimId}/revisions")
    List<ObjectNode> revisions(@PathVariable String claimId, HttpServletRequest request) {
        return history.revisions(auth.requireUser(request), claimId);
    }

    @GetMapping("/claims/{claimId}/evidence")
    List<HistoryService.Evidence> evidence(@PathVariable String claimId, HttpServletRequest request) {
        return history.evidence(auth.requireUser(request), claimId);
    }

    @GetMapping("/stats")
    HistoryService.Stats stats(HttpServletRequest request) {
        return history.stats(auth.requireUser(request));
    }

    private static long pageArgument(String name, String value, long defaultValue, long max) {
        if (value == null) {
            return defaultValue;
        }
        long number;
        try {
            number = Long.parseLong(value.strip());
        } catch (NumberFormatException error) {
            throw queryError(name, value, "int_parsing", "Input should be a valid integer, unable to parse string as an integer", Map.of());
        }
        if (number < 1) {
            throw queryError(name, value, "greater_than_equal", "Input should be greater than or equal to 1", Map.of("ge", 1));
        }
        if (number > max) {
            throw queryError(name, value, "less_than_equal", "Input should be less than or equal to " + max, Map.of("le", max));
        }
        return number;
    }

    private static ApiProblem queryError(String name, String input, String type, String message, Map<String, Number> context) {
        var error = new java.util.LinkedHashMap<String, Object>();
        error.put("type", type);
        error.put("loc", List.of("query", name));
        error.put("msg", message);
        error.put("input", input);
        if (!context.isEmpty()) {
            error.put("ctx", context);
        }
        return new ApiProblem(HttpStatus.UNPROCESSABLE_CONTENT, List.of(error));
    }
}
