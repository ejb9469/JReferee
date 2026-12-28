package testing.selfcheck;

import io.GameImporter;
import io.catalog.*;
import io.catalog.backstabbr.BackstabbrCatalogImporter;
import io.persistence.InMemoryCatalogStore;
import parsing.backstabbr.BackstabbrGameClient;
import parsing.backstabbr.BackstabbrParser;

import javax.net.ssl.*;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

public final class BackstabbrImporterSelfCheck {

    private static final String URL = BackstabbrParserSelfCheck.URL;
    private static int checks;

    private BackstabbrImporterSelfCheck() { }

    public static void main(String[] args) throws Exception {
        StubClient http = new StubClient();
        try (BackstabbrGameClient client = new BackstabbrGameClient(http, Duration.ZERO);
             GameCatalog catalog = new GameCatalog(new InMemoryCatalogStore())) {
            GameImporter<String, CatalogGame> importer = new BackstabbrCatalogImporter(catalog, client);
            CatalogGame first = importer.importGame(URL);
            require(first.source().source() == GameSource.BACKSTABBR && first.sourcePhaseCount() == 3,
                    "Import through the polymorphic contract into the shared catalog");
            require(first.source().externalKey().equals("5104611115794432")
                            && first.source().canonicalUri().toString().equals(URL)
                            && first.sourcePayloadSha256().equals(SourceFingerprints.sha256Hex(first.sourcePayload())),
                    "Persist canonical identity and raw evidence fingerprint");
            require(new BackstabbrParser().parse(first.sourcePayload()).positions().size() == 3,
                    "Catalog payload must be readable by the browser adapter");
            require(http.requests.size() == 5 && http.requests.getLast().endsWith("/1901/winter"),
                    "Use sorted, deduplicated history links and include the current season");
            catalog.updateMetadata(first.id(), "Keep notes", List.of("reviewed"));
            CatalogGame refreshed = importer.importGame(
                    "http://backstabbr.com/game/Renamed-game/5104611115794432/1901/spring");
            require(refreshed.id().equals(first.id()) && catalog.all().size() == 1
                            && refreshed.metadata().notes().equals("Keep notes")
                            && refreshed.metadata().tags().equals(List.of("reviewed")),
                    "Refresh a provider-local identity without replacing user metadata");
            catalog.catalog(new GameSourceReference(GameSource.DIPLOBN, first.source().externalKey(),
                            URI.create("https://diplobn.com/game/"), null),
                    "Same numeric ID", null, "{}", SourceFingerprints.sha256Hex("{}"), 0);
            require(catalog.all().size() == 2, "Other providers' identities must remain distinct");

            http.pages.put(URL + "/1901/fall", new Reply(200, BackstabbrParserSelfCheck.spring(), Map.of()));
            int before = http.requests.size();
            expectFailure(() -> importer.importGame(URL), "Wrong-season response must abort acquisition");
            require(http.requests.size() == before + 4 && catalog.find(first.id()).orElseThrow().equals(refreshed),
                    "Failed downloads must stop before further requests and preserve the catalog");
            http.reset();
            http.pages.put(URL + "/ajax/history", new Reply(200, "<html>Login required</html>", Map.of()));
            expectFailure(() -> importer.importGame(URL), "Missing history must not become a single-season success");
            http.reset();
            http.pages.put(URL, new Reply(429, "Rate limited", Map.of("Retry-After", List.of("60"))));
            try {
                importer.importGame(URL);
                throw new AssertionError("HTTP failure accepted");
            } catch (IOException expected) {
                require(expected.getMessage().contains("429") && expected.getMessage().contains("Retry-After=60"),
                        "Surface HTTP failures and retry guidance");
            }
            http.reset();
            String redirected = URL.replace("/game/", "/game/Named-game/");
            http.pages.put(URL, new Reply(302, "", Map.of("Location", List.of(redirected))));
            http.pages.put(redirected, new Reply(200, BackstabbrParserSelfCheck.winter(), Map.of()));
            require(importer.importGame(URL).id().equals(first.id()), "Follow same-game canonical redirects");
            http.reset();
            http.pages.put(URL, new Reply(302, "", Map.of("Location", List.of("https://evil.invalid/game/17"))));
            before = http.requests.size();
            expectFailure(() -> importer.importGame(URL), "Reject foreign redirects");
            require(http.requests.size() == before + 1, "Never request a foreign redirect target");
            http.reset();
            http.interrupt = true;
            try {
                importer.importGame(URL);
                throw new AssertionError("Interruption swallowed");
            } catch (InterruptedException expected) {
                checks++;
            }
        }
        require(http.closed, "Close the owned HTTP client");
        System.out.println("BackstabbrImporterSelfCheck passed: " + checks + " checks");
    }

    private record Reply(int status, String body, Map<String, List<String>> headers) { }

    private static final class StubClient extends HttpClient {
        final Map<String, Reply> pages = new HashMap<>();
        final List<String> requests = new ArrayList<>();
        boolean closed;
        boolean interrupt;

        StubClient() { reset(); }

        void reset() {
            pages.clear();
            pages.put(URL, new Reply(200, BackstabbrParserSelfCheck.winter(), Map.of()));
            pages.put(URL + "/ajax/history", new Reply(200, """
                    <table><tr><td><a href="%s/1901/fall">Fall</a></td>
                    <td><a href="1901/spring">Spring</a></td>
                    <td><a href="1901/spring">Repeated navigation link</a></td></tr></table>
                    """.formatted(URL), Map.of()));
            pages.put(URL + "/1901/spring", new Reply(200, BackstabbrParserSelfCheck.spring(), Map.of()));
            pages.put(URL + "/1901/fall", new Reply(200, BackstabbrParserSelfCheck.page("Fall", 1901, null), Map.of()));
            pages.put(URL + "/1901/winter", new Reply(200, BackstabbrParserSelfCheck.winter(), Map.of()));
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException {
            requests.add(request.uri().toString());
            if (interrupt)
                throw new InterruptedException("Fixture interruption");
            Reply reply = pages.get(request.uri().toString());
            if (reply == null)
                throw new IOException("Unexpected request: " + request.uri());
            HttpHeaders headers = HttpHeaders.of(reply.headers(), (name, value) -> true);
            var subscriber = handler.apply(new HttpResponse.ResponseInfo() {
                @Override public int statusCode() { return reply.status(); }
                @Override public HttpHeaders headers() { return headers; }
                @Override public Version version() { return Version.HTTP_1_1; }
            });
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override public void request(long count) { }
                @Override public void cancel() { }
            });
            subscriber.onNext(List.of(ByteBuffer.wrap(reply.body().getBytes(StandardCharsets.UTF_8))));
            subscriber.onComplete();
            T body = subscriber.getBody().toCompletableFuture().join();
            return new HttpResponse<>() {
                @Override public int statusCode() { return reply.status(); }
                @Override public HttpRequest request() { return request; }
                @Override public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
                @Override public HttpHeaders headers() { return headers; }
                @Override public T body() { return body; }
                @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
                @Override public URI uri() { return request.uri(); }
                @Override public Version version() { return Version.HTTP_1_1; }
            };
        }

        @Override public void close() { closed = true; }
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { throw new UnsupportedOperationException(); }
        @Override public SSLParameters sslParameters() { return new SSLParameters(); }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push) {
            throw new UnsupportedOperationException();
        }
    }

    @FunctionalInterface
    private interface Operation { void run() throws Exception; }

    private static void expectFailure(Operation action, String message) throws Exception {
        try {
            action.run();
            throw new AssertionError(message);
        } catch (IOException | IllegalArgumentException expected) {
            checks++;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
        checks++;
    }
}
