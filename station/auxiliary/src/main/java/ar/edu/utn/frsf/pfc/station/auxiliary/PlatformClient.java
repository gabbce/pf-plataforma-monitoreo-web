package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ExecutionException;

import org.springframework.core.env.Environment;

final class PlatformClient implements AutoCloseable {

    private static final Set<String> LOCAL = Set.of("localhost", "127.0.0.1", "[::1]", "host.docker.internal");

    private final URI endpoint;
    private final Path tokenFile;
    private final Duration timeout;
    private final HttpClient http;

    static PlatformClient from(Environment env) {
        return new PlatformClient(URI.create(env.getRequiredProperty("station.platform-url")),
                Path.of(env.getRequiredProperty("station.token-file")),
                env.getProperty("station.connect-timeout", Duration.class, Duration.ofSeconds(5)),
                env.getProperty("station.request-timeout", Duration.class, Duration.ofSeconds(10)));
    }

    PlatformClient(URI origin, Path tokenFile, Duration connectTimeout, Duration timeout) {
        if (origin.getHost() == null || origin.getUserInfo() != null || origin.getQuery() != null
                || origin.getFragment() != null || !Set.of("", "/").contains(origin.getPath())
                || !("https".equals(origin.getScheme())
                    || ("http".equals(origin.getScheme()) && LOCAL.contains(origin.getHost())))) {
            throw new IllegalArgumentException("Expected HTTPS platform origin or local HTTP development origin");
        }
        if (!timeout.isPositive()) {
            throw new IllegalArgumentException("Invalid request timeout");
        }
        this.endpoint = origin.resolve("/integration/v1/");
        this.tokenFile = tokenFile;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    HttpRequest.Builder request(String path) throws IOException {
        String token;
        try (var input = Files.newInputStream(tokenFile)) {
            token = new String(input.readNBytes(67), StandardCharsets.US_ASCII);
        }
        if (!token.matches("[0-9a-f]{64}(?:\\r?\\n)?")) {
            throw new IOException("Invalid Station credential file");
        }
        return HttpRequest.newBuilder(endpoint.resolve(path)).timeout(timeout)
                .header("Authorization", "Bearer " + token.stripTrailing());
    }

    <T> java.net.http.HttpResponse<T> send(HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return http.send(request, handler);
    }

    <T> java.net.http.HttpResponse<T> send(HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler,
            WorkSessions.Permit permit) throws IOException, InterruptedException {
        try {
            var response = permit.dispatch(() -> http.sendAsync(request, handler));
            try {
                return response.get();
            } catch (InterruptedException interrupted) {
                response.cancel(true);
                throw interrupted;
            }
        } catch (SQLException | ExecutionException failure) {
            throw new IOException("Station request failed", failure);
        }
    }

    @Override
    public void close() {
        http.close();
    }
}
