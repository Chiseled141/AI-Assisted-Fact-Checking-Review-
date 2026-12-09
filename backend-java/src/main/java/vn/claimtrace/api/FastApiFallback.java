package vn.claimtrace.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Collections;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

@RestController
public class FastApiFallback {
    private static final List<String> REQUEST_HEADERS = List.of("Accept", "Content-Type", "Cookie");
    private static final List<String> RESPONSE_HEADERS = List.of(
        "Content-Type", "Content-Encoding", "Set-Cookie", "Allow", "Retry-After", "Cache-Control"
    );

    private final String origin;
    private final RestClient client;

    FastApiFallback(
        @Value("${claimtrace.fastapi-url}") URI upstream,
        @Value("${claimtrace.fastapi-read-timeout:180s}") Duration timeout
    ) {
        var scheme = upstream.getScheme();
        var path = upstream.getRawPath();
        if (!("http".equals(scheme) || "https".equals(scheme)) || upstream.getHost() == null
            || upstream.getRawUserInfo() != null || upstream.getRawQuery() != null
            || upstream.getRawFragment() != null || !(path.isEmpty() || path.equals("/"))) {
            throw new IllegalArgumentException("claimtrace.fastapi-url must be an HTTP origin");
        }
        origin = scheme + "://" + upstream.getRawAuthority();
        var http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(timeout);
        client = RestClient.builder().requestFactory(factory).build();
    }

    @RequestMapping({"/api", "/api/**"})
    public void forward(HttpServletRequest incoming, HttpServletResponse outgoing) {
        String target = origin + incoming.getRequestURI();
        if (incoming.getQueryString() != null) {
            target += "?" + incoming.getQueryString();
        }
        var request = client.method(HttpMethod.valueOf(incoming.getMethod()))
            .uri(URI.create(target))
            .headers(headers -> {
                for (String name : REQUEST_HEADERS) {
                    headers.addAll(name, Collections.list(incoming.getHeaders(name)));
                }
                if (incoming.getContentLengthLong() > 0) {
                    headers.setContentLength(incoming.getContentLengthLong());
                }
                // Uvicorn trusts the local proxy for addresses used by its login rate limit.
                headers.set("X-Forwarded-For", incoming.getRemoteAddr());
            });
        if (incoming.getContentLengthLong() > 0 || incoming.getHeader("Transfer-Encoding") != null) {
            request.body(output -> {
                incoming.getInputStream().transferTo(output);
            });
        }
        try {
            request.exchange((sent, response) -> {
                outgoing.setStatus(response.getStatusCode().value());
                for (String name : RESPONSE_HEADERS) {
                    var values = response.getHeaders().get(name);
                    if (values != null) {
                        values.forEach(value -> outgoing.addHeader(name, value));
                    }
                }
                var location = response.getHeaders().getLocation();
                if (location != null) {
                    String value = location.toString();
                    outgoing.setHeader("Location", value.startsWith(origin + "/")
                        ? value.substring(origin.length()) : value);
                }
                response.getBody().transferTo(outgoing.getOutputStream());
                return null;
            });
        } catch (ResourceAccessException error) {
            if (outgoing.isCommitted()) {
                throw error;
            }
            outgoing.resetBuffer();
            throw new ApiProblem(HttpStatus.BAD_GATEWAY, "The FastAPI service is unavailable.");
        }
    }
}
