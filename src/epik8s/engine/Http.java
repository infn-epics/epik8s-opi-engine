package epik8s.engine;

import com.sun.net.httpserver.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/** The little both servers need: a shared key on every request, small bodies, JSON answers. */
final class Http {
    private static final int MAX_BODY = 1 << 20;
    interface Page { void handle(HttpExchange x) throws Exception; }
    private Http() { }

    static void on(final HttpServer http, final String path, final byte[] key, final Page page) {
        http.createContext(path, x -> {
            try (x) {
                final String given = x.getRequestHeaders().getFirst("X-Engine-Key");
                if (given == null || !MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), key)) { json(x, 401, Map.of("error", "Not allowed")); return; }
                if (!x.getRequestURI().getPath().equals(path)) { json(x, 404, Map.of("error", "Not found")); return; }
                try { page.handle(x); } catch (final com.fasterxml.jackson.core.JacksonException | ClassCastException | NullPointerException | IndexOutOfBoundsException | IllegalArgumentException ex) { json(x, 400, Map.of("error", "Malformed request")); }
                catch (final IOException gone) { throw gone; }
                catch (final Throwable ex) { System.err.println(path + ": " + ex); json(x, 500, Map.of("error", "The display engine failed")); }
            } catch (final IOException gone) { /* the other side left */ } catch (final Throwable ex) { System.err.println(path + ": " + ex); }
        });
    }
    static byte[] body(final HttpExchange x) throws IOException {
        final byte[] b = x.getRequestBody().readNBytes(MAX_BODY + 1);
        if (b.length > MAX_BODY) throw new IllegalArgumentException("too long");
        return b;
    }
    static void json(final HttpExchange x, final int code, final Object value) throws IOException {
        if (x.getResponseCode() != -1) return;
        final byte[] b = PvwsSource.JSON.writeValueAsBytes(value);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
    }
}
