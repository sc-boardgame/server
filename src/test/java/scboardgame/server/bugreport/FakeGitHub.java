package scboardgame.server.bugreport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A local stand-in for {@code api.github.com}, bound to an ephemeral loopback port.
 *
 * <p><b>This is the reason no test in this package can ever create a real issue.</b> {@code
 * SC_BUGREPORT_GITHUB_API_BASE_URL} points {@link HttpGitHubIssues} here instead, so the endpoint
 * tests exercise the genuine HTTP path — real request, real headers, real JSON parsing of the
 * response — against something that records what it was sent rather than publishing it. Testing
 * this against the user's own repository would leave a permanent, visible trail of noise issues;
 * "it only ran once" is not a property a test suite has.
 *
 * <p>It also lets a test do the one thing the real GitHub never would: <b>echo the {@code
 * Authorization} header back in an error body</b>. That is the hostile case {@code
 * TokenNeverLeaksTest} needs, and there is no way to provoke it upstream.
 */
final class FakeGitHub implements AutoCloseable {

    /** One received issue, in the only two dimensions these tests care about. */
    record Received(String path, String authorization, String body) {
    }

    private final HttpServer server;
    private final List<Received> received = Collections.synchronizedList(new ArrayList<>());

    private volatile int status = 201;
    private volatile String body = "{\"number\":42,\"html_url\":\"https://github.com/acme/widgets/issues/42\"}";
    private volatile boolean echoAuthorization;
    private volatile boolean isPrivate = true;

    private FakeGitHub(HttpServer server) {
        this.server = server;
    }

    static FakeGitHub start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        FakeGitHub fake = new FakeGitHub(server);
        server.createContext("/", fake::handle);
        server.start();
        return fake;
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Answers every subsequent request with {@code status} and {@code body}. */
    void respondWith(int status, String body) {
        this.status = status;
        this.body = body;
    }

    /**
     * Makes the error body quote the {@code Authorization} header it received — the worst case a
     * real upstream could plausibly produce, and the one a naive "just include the response body in
     * the error" implementation leaks a personal access token through.
     */
    void echoAuthorizationInResponse() {
        this.echoAuthorization = true;
    }

    /** Lets everybody read the issues. */
    void makePublic() {
        this.isPrivate = false;
    }

    List<Received> received() {
        return List.copyOf(received);
    }

    Received onlyRequest() {
        List<Received> all = received();
        if (all.size() != 1) {
            throw new AssertionError("expected exactly one request to GitHub, got " + all.size());
        }
        return all.get(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String requestBody;
        try (InputStream in = exchange.getRequestBody()) {
            requestBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (exchange.getRequestMethod().equals("GET")) {
            answer(exchange, 200, "{\"private\":" + isPrivate + "}");
            return;
        }
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        received.add(new Received(exchange.getRequestURI().getPath(), authorization, requestBody));

        String responseBody = echoAuthorization
                ? "{\"message\":\"Bad credentials for " + authorization + "\"}"
                : body;
        answer(exchange, status, responseBody);
    }

    private static void answer(HttpExchange exchange, int status, String responseBody) throws IOException {
        byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
