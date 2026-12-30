package epik8s.engine;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Entrance of the display engine: starts one {@link Worker} per user and passes requests on. It trusts the dashboard backend,
 * which has checked the login and names the user; the shared key keeps everybody else out.
 *
 *   ENGINE_KEY        shared with the backend (OPI_ENGINE_KEY), at least 16 characters
 *   ENGINE_USERS      users at the same time (default 8)
 *   ENGINE_IDLE       seconds without an open display after which a user's process ends (default 300)
 *   ENGINE_PORT, ENGINE_BIND   default 8790 on 127.0.0.1
 *   ENGINE_JAVA_OPTS  for the workers, default DEFAULT_OPTS
 *   ENGINE_PRINT      "true" sends what scripts print to the log
 *   ENGINE_WRAP       command put before the workers' java, e.g. a sandbox
 *   ENGINE_WORK       folder for scripts' files (OPIDATA), one below it per user
 */
public class Supervisor {
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).executor(Executors.newVirtualThreadPerTaskExecutor()).build();
    private static final Map<String, User> USERS = new HashMap<>();
    private static final int MAX = env("ENGINE_USERS", 8), IDLE = env("ENGINE_IDLE", 300);
    /** Small rather than fast: a user's process mostly waits for the next change. */
    private static final String DEFAULT_OPTS = "-Xmx256m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25";
    private static String[] args;
    private static Path work;

    static class User {
        final Process process; final String key = UUID.randomUUID().toString() + UUID.randomUUID(); final int port;
        final AtomicInteger open = new AtomicInteger();
        volatile long last = System.nanoTime();

        User(final String name) throws Exception {
            final Path home = work.resolve(UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString());
            Files.createDirectories(home.resolve("tmp"));
            final List<String> cmd = new ArrayList<>(words("ENGINE_WRAP", ""));
            cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            cmd.addAll(words("ENGINE_JAVA_OPTS", DEFAULT_OPTS));
            // Without memory a process hangs and its displays stand still: end it, so that the user is told and can open them again.
            cmd.add("-XX:+ExitOnOutOfMemoryError");
            if (System.getProperty("archive") != null) cmd.add("-XX:SharedArchiveFile=" + System.getProperty("archive"));
            for (final String p : List.of("pvws", "settings", "opi", "max.displays")) if (System.getProperty(p) != null) cmd.add("-D" + p + "=" + System.getProperty(p));
            cmd.addAll(List.of("-Duser.home=" + home, "-Djava.io.tmpdir=" + home.resolve("tmp"), "-Dphoebus.user=" + home, "-cp", System.getProperty("java.class.path"), "epik8s.engine.Worker"));
            cmd.addAll(List.of(args));
            final ProcessBuilder b = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT);
            b.environment().clear();
            b.environment().putAll(Map.of("ENGINE_WORKER_KEY", key, "OPIDATA", home.toString(), "HOME", home.toString(), "LANG", "C.UTF-8", "MALLOC_ARENA_MAX", "2"));
            if (System.getenv("ENGINE_PRINT") != null) b.environment().put("ENGINE_PRINT", System.getenv("ENGINE_PRINT"));
            process = b.start();
            final BufferedReader out = process.inputReader();
            final CompletableFuture<Integer> ready = new CompletableFuture<>();
            Thread.startVirtualThread(() -> {
                try { for (String l; (l = out.readLine()) != null;) if (l.startsWith("PORT ")) ready.complete(Integer.parseInt(l.substring(5))); } catch (final IOException ignored) { }
                ready.completeExceptionally(new IOException("The display process ended"));
            });
            try { port = ready.get(40, TimeUnit.SECONDS); } catch (final Exception ex) { process.destroyForcibly(); throw ex; }
        }
        HttpRequest.Builder to(final String path) { return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("X-Engine-Key", key); }
    }

    private static int env(final String n, final int d) { final String v = System.getenv(n); return v == null || v.isBlank() ? d : Integer.parseInt(v.trim()); }
    private static List<String> words(final String n, final String d) { final String v = System.getenv(n) == null ? d : System.getenv(n); return v.isBlank() ? List.of() : List.of(v.trim().split("\\s+")); }

    private static synchronized User user(final String name, final boolean start) throws Exception {
        final User u = USERS.get(name);
        if (u != null && u.process.isAlive()) return u;
        USERS.remove(name);
        if (!start) return null;
        if (USERS.size() >= MAX) {
            // Make room by ending the process that has been without displays for longest.
            final var idle = USERS.entrySet().stream().filter(e -> e.getValue().open.get() == 0).min(Comparator.comparingLong(e -> e.getValue().last));
            if (idle.isEmpty()) return null;
            idle.get().getValue().process.destroy();
            USERS.remove(idle.get().getKey());
        }
        final User n = new User(name);
        USERS.put(name, n);
        return n;
    }

    private static synchronized void sweep() {
        USERS.values().removeIf(u -> {
            if (u.process.isAlive() && (u.open.get() > 0 || System.nanoTime() - u.last < IDLE * 1_000_000_000L)) return false;
            u.process.destroy();
            return true;
        });
    }

    public static void main(final String[] a) throws Exception {
        args = a;
        final String key = System.getenv("ENGINE_KEY");
        if (key == null || key.length() < 16) { System.err.println("Set ENGINE_KEY to a secret of at least 16 characters"); System.exit(2); }
        work = Path.of(Optional.ofNullable(System.getenv("ENGINE_WORK")).orElse("work/users")).toAbsolutePath();
        Files.createDirectories(work);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { synchronized (Supervisor.class) { USERS.values().forEach(u -> u.process.destroy()); } }));
        Executors.newSingleThreadScheduledExecutor(r -> { final Thread t = new Thread(r, "Sweep"); t.setDaemon(true); return t; }).scheduleWithFixedDelay(Supervisor::sweep, 10, 10, TimeUnit.SECONDS);

        final byte[] secret = key.getBytes(StandardCharsets.UTF_8);
        final HttpServer http = HttpServer.create(new InetSocketAddress(Optional.ofNullable(System.getenv("ENGINE_BIND")).orElse("127.0.0.1"), env("ENGINE_PORT", 8790)), 0);
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.createContext("/healthz", x -> { try (x) { Http.json(x, 200, Map.of("ok", true)); } });
        Http.on(http, "/session", secret, x -> {
            final User u = user(name(x), true);
            if (u == null) { Http.json(x, 503, Map.of("error", "All " + MAX + " places of the display engine are taken: try again later")); return; }
            u.open.incrementAndGet();
            try {
                final var r = CLIENT.send(u.to("/session").POST(HttpRequest.BodyPublishers.ofByteArray(Http.body(x))).build(), HttpResponse.BodyHandlers.ofInputStream());
                pass(x, r);
            } finally { u.open.decrementAndGet(); u.last = System.nanoTime(); }
        });
        Http.on(http, "/act", secret, x -> {
            final User u = user(name(x), false);
            if (u == null) { Http.json(x, 404, Map.of("error", "This display is not open any more")); return; }
            pass(x, CLIENT.send(u.to("/act").POST(HttpRequest.BodyPublishers.ofByteArray(Http.body(x))).build(), HttpResponse.BodyHandlers.ofInputStream()));
        });
        Http.on(http, "/status", secret, x -> {
            final List<Map<String, Object>> list = new ArrayList<>();
            final List<User> all;
            synchronized (Supervisor.class) { all = List.copyOf(USERS.values()); }
            for (final User u : all) try {
                final Map<String, Object> m = PvwsSource.JSON.readValue(CLIENT.send(u.to("/status").build(), HttpResponse.BodyHandlers.ofString()).body(), Map.class);
                m.put("pid", u.process.pid());
                list.add(m);
            } catch (final IOException ignored) { }
            Http.json(x, 200, Map.of("max", MAX, "users", list));
        });
        http.start();
        System.out.println("Display engine on port " + http.getAddress().getPort());
    }

    private static String name(final HttpExchange x) {
        final String n = x.getRequestHeaders().getFirst("X-Engine-User");
        if (n == null || n.isBlank() || n.length() > 300) throw new IllegalArgumentException("user");
        return n;
    }

    private static void pass(final HttpExchange x, final HttpResponse<InputStream> r) throws IOException {
        try (InputStream in = r.body()) {
            r.headers().firstValue("Content-Type").ifPresent(t -> x.getResponseHeaders().set("Content-Type", t));
            x.sendResponseHeaders(r.statusCode(), 0);
            final OutputStream o = x.getResponseBody();
            final byte[] b = new byte[16384];
            for (int n; (n = in.read(b)) >= 0;) { o.write(b, 0, n); o.flush(); }
        }
    }
}
