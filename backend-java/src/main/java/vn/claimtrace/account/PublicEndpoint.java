package vn.claimtrace.account;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;

import org.apache.hc.client5.http.DnsResolver;
import vn.claimtrace.api.ApiInput;

public final class PublicEndpoint implements DnsResolver {
    public static final String INVALID = "Enter a public HTTPS API base URL without a query or fragment.";

    public static void validate(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null || uri.getUserInfo() != null
                || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !host.matches("(?i)[a-z0-9.-]+\\.[a-z][a-z0-9-]*\\.?")) {
                throw new IllegalArgumentException();
            }
            new PublicEndpoint().resolve(host);
        } catch (IllegalArgumentException | UnknownHostException invalid) {
            throw ApiInput.invalid(INVALID);
        }
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] addresses = InetAddress.getAllByName(host);
        if (addresses.length == 0 || Arrays.stream(addresses).anyMatch(address -> !publicAddress(address))) {
            throw new UnknownHostException("A custom model endpoint must resolve to public addresses.");
        }
        return addresses;
    }

    @Override
    public String resolveCanonicalHostname(String host) {
        return host;
    }

    private static boolean publicAddress(InetAddress address) {
        byte[] ip = address.getAddress();
        int first = ip[0] & 255;
        int second = ip[1] & 255;
        int third = ip[2] & 255;
        if (ip.length == 4) {
            return !(first == 0 || first == 10 || first == 127 || first >= 224
                || (first == 100 && second >= 64 && second <= 127)
                || (first == 169 && second == 254) || (first == 172 && second >= 16 && second <= 31)
                || (first == 192 && (second == 168 || (second == 0 && (third == 0 || third == 2)) || (second == 88 && third == 99)))
                || (first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100)))
                || (first == 203 && second == 0 && third == 113));
        }
        return (first & 224) == 32 && !(first == 32 && (second == 2 || (second == 1 && (third < 2 || third == 13)))
            || (first == 63 && second == 255));
    }
}
