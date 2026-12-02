package ui;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;

/** Shared response writing; callers supply content types and additional security headers. */
public final class HttpResponses {

    private HttpResponses() { }

    public static void send(HttpExchange exchange, int status, String contentType, byte[] content)
            throws IOException {
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, content.length);
        try (var body = exchange.getResponseBody()) {
            body.write(content);
        }
    }
}
