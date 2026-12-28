package parsing.backstabbr;

import domain.GamePhase;
import game.GameMoment;
import game.record.GameHistory;
import io.catalog.SourceFingerprints;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

import static io.json.JsonEscaper.appendString;

/** Acquires one serial stream of public Backstabbr game histories. */
public final class BackstabbrGameClient implements AutoCloseable {

    private static final Pattern GAME_PATH = Pattern.compile(
            "/game/(?:[^/]+/)?([0-9]+)(?:/(?:[0-9]{4}/(?:spring|fall|winter)|ajax/history))?/?");
    private static final Pattern SEASON_PATH = Pattern.compile("/([0-9]{4})/(spring|fall|winter)/?$");
    private static final int MAX_SEASONS = 1000;

    private final HttpClient client;
    private final Duration delay;
    private final BackstabbrParser parser = new BackstabbrParser();
    private boolean requested;

    public record DownloadedGame(URI canonicalUri, String title, String sourceJson, GameHistory history) { }

    public BackstabbrGameClient() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build(), Duration.ofSeconds(1));
    }

    /** Takes ownership of the supplied client, including closing it. */
    public BackstabbrGameClient(HttpClient client, Duration delay) {
        this.client = Objects.requireNonNull(client, "client");
        this.delay = Objects.requireNonNull(delay, "delay");
        if (client.followRedirects() != HttpClient.Redirect.NEVER)
            throw new IllegalArgumentException("Automatic redirects must be disabled");
        if (delay.isNegative())
            throw new IllegalArgumentException("Request delay must not be negative");
    }

    public DownloadedGame downloadGamePage(String url) throws IOException, InterruptedException {
        URI canonical = canonicalUri(URI.create(Objects.requireNonNull(url, "url")));
        BackstabbrParser.Page current = parser.parsePage(read(canonical, canonical));
        GameMoment boundary = current.position().moment();
        URI directory = URI.create(canonical + "/");
        String navigation = read(directory.resolve("ajax/history"), canonical);
        SortedMap<GameMoment, URI> seasons = new TreeMap<>();
        for (String link : new BackstabbrPage(navigation).links) {
            URI uri = directory.resolve(link);
            var match = SEASON_PATH.matcher(uri.getPath());
            if (!match.find())
                continue;
            if (!canonical.equals(canonicalUri(uri)))
                throw new IOException("History contains a different game: " + uri);
            GamePhase phase = switch (match.group(2)) {
                case "spring" -> GamePhase.SPRING_MOVEMENT;
                case "fall" -> GamePhase.FALL_MOVEMENT;
                case "winter" -> GamePhase.WINTER_ADJUSTMENT;
                default -> throw new AssertionError();
            };
            GameMoment moment = new GameMoment(Integer.parseInt(match.group(1)), phase);
            if (moment.compareTo(boundary) > 0)
                throw new IOException("Backstabbr history advanced during acquisition; import again");
            seasons.put(moment, directory.resolve(BackstabbrParser.seasonPath(moment)));
            if (seasons.size() > MAX_SEASONS)
                throw new IOException("Backstabbr history exceeds " + MAX_SEASONS + " seasons");
        }
        if (seasons.isEmpty())
            throw new IOException("Backstabbr history contains no season links");
        seasons.put(boundary, directory.resolve(BackstabbrParser.seasonPath(boundary)));
        if (seasons.size() > MAX_SEASONS)
            throw new IOException("Backstabbr history exceeds " + MAX_SEASONS + " seasons");

        StringBuilder payload = new StringBuilder("{\"schema\":");
        appendString(payload, BackstabbrParser.SCHEMA);
        payload.append(",\"url\":");
        appendString(payload, canonical.toString());
        payload.append(",\"pages\":[");
        boolean first = true;
        for (var entry : seasons.entrySet()) {
            String html = read(entry.getValue(), canonical);
            if (!parser.parsePage(html).position().moment().equals(entry.getKey()))
                throw new IOException("Backstabbr returned a different season at " + entry.getValue());
            if (!first)
                payload.append(',');
            payload.append("{\"url\":");
            appendString(payload, entry.getValue().toString());
            payload.append(",\"sha256\":");
            appendString(payload, SourceFingerprints.sha256Hex(html));
            payload.append(",\"html\":");
            appendString(payload, html);
            payload.append('}');
            first = false;
        }
        String source = payload.append("]}").toString();
        return new DownloadedGame(canonical, current.title(), source, parser.parse(source));
    }

    /** Accepts public game and season URLs, normalizing host, slug, and protocol. */
    public static URI canonicalUri(URI uri) {
        Objects.requireNonNull(uri, "uri");
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || !("backstabbr.com".equalsIgnoreCase(uri.getHost())
                || "www.backstabbr.com".equalsIgnoreCase(uri.getHost()))
                || uri.getUserInfo() != null || uri.getRawQuery() != null
                || uri.getPort() != -1 && uri.getPort() != ("https".equals(uri.getScheme()) ? 443 : 80))
            throw new IllegalArgumentException("Expected a public Backstabbr game URL: " + uri);
        var match = GAME_PATH.matcher(uri.getRawPath());
        if (!match.matches())
            throw new IllegalArgumentException("Unsupported Backstabbr game path: " + uri);
        long id;
        try {
            id = Long.parseLong(match.group(1));
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("Backstabbr game ID exceeds Java long range", exception);
        }
        if (id <= 0)
            throw new IllegalArgumentException("Backstabbr game ID must be positive");
        return URI.create("https://www.backstabbr.com/game/" + id);
    }

    private String read(URI uri, URI game) throws IOException, InterruptedException {
        for (int redirects = 0; redirects <= 5; redirects++) {
            if (!"https".equals(uri.getScheme()) || !game.equals(canonicalUri(uri)))
                throw new IOException("Unexpected Backstabbr redirect: " + uri);
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedException("Backstabbr import interrupted");
            if (requested)
                Thread.sleep(delay);
            requested = true;
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                    .header("Accept", "text/html")
                    .header("User-Agent", "JReferee-Backstabbr-Importer/1.0").GET().build();
            HttpResponse<String> response = client.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 200)
                return response.body();
            if (Set.of(301, 302, 303, 307, 308).contains(response.statusCode())) {
                String location = response.headers().firstValue("Location")
                        .orElseThrow(() -> new IOException("Backstabbr redirect has no Location"));
                uri = uri.resolve(location);
                continue;
            }
            throw new IOException("HTTP " + response.statusCode() + " at " + uri
                    + response.headers().firstValue("Retry-After").map(value -> "; Retry-After=" + value).orElse(""));
        }
        throw new IOException("Too many Backstabbr redirects");
    }

    @Override
    public void close() {
        client.close();
    }
}