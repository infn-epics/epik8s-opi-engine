package epik8s.engine;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.*;
import java.util.regex.Pattern;
import org.phoebus.framework.preferences.PropertyPreferenceLoader;

/**
 * Runs the displays of one user. Phoebus keeps local PVs and Python modules once per program, so every user has a program
 * of their own. Listens on 127.0.0.1 for the {@link Supervisor}, and ends when that ends.
 *   POST /session  { file, macros } or { key }   answers with one JSON message per line until either side closes
 *                                               `tag`, if given, names it for closing
 *   POST /act      { session, do, … } or { do: "close", tag }
 */
public class Worker {
    static final int MAX_DISPLAYS = Integer.getInteger("max.displays", 12);

    /** Phoebus finds plug-ins by name. Leave out those that draw or open windows; ours are in the class folder. */
    static class Plugins extends ClassLoader {
        Plugins(final ClassLoader parent) { super(parent); }
        @Override public Enumeration<URL> getResources(final String name) throws IOException {
            final List<URL> all = Collections.list(super.getResources(name));
            if (name.endsWith("WidgetRepresentationsService") || name.endsWith("spi.ActionHandler")) all.removeIf(u -> u.toString().startsWith("jar:") && !u.toString().contains("/engine.jar!"));
            return Collections.enumeration(all);
        }
    }

    // ── Input from a link ──
    // Phoebus pastes macros into rules and scripts and accepts web addresses as file names, so a crafted link could bring its
    // own code. Displays opened from a display are not limited: their macros come from the display files (Session.OPENED).

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][\\w.\\-]{0,60}"), VALUE = Pattern.compile("[^()'\"`\\\\;\\p{Cntrl}]{0,2000}"),
        CODE = Pattern.compile("(?i)\\b(exec|eval|import|lambda|print)\\b|(?<![a-z])(?!(loc|sim|ca|pva)://)[a-z][a-z0-9+.\\-]*:/|//(?<!://)");

    static String checkMacros(final Map<String, String> macros) {
        if (macros.size() > 100) return "Too many macros";
        for (final var e : macros.entrySet()) {
            if (!NAME.matcher(e.getKey()).matches()) return "Not a macro name: " + e.getKey();
            if (!VALUE.matcher(e.getValue()).matches() || CODE.matcher(e.getValue()).find()) return "The value of macro " + e.getKey() + " is not accepted from a link";
        }
        return null;
    }
    static String checkFile(final Path root, final String opi, final String file) {
        try {
            final Path p = root.resolve(file).toRealPath();
            return file.endsWith(".bob") && p.startsWith(root.resolve(opi).toRealPath()) && Files.isRegularFile(p) ? null : "Not a display of this beamline";
        } catch (final Exception ex) { return "Display not found: " + file; }
    }

    public static void main(final String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        Thread.currentThread().setContextClassLoader(new Plugins(Worker.class.getClassLoader()));
        // Displays, scripts and pictures are read from the repository only.
        URL.setURLStreamHandlerFactory(p -> !p.startsWith("http") && !p.equals("ftp") ? null : new URLStreamHandler() {
            @Override protected URLConnection openConnection(final URL u) throws IOException { throw new IOException("Web addresses are not opened here: " + u.getHost()); }
        });
        final Path root = Path.of(args[0]).toRealPath();
        final String opi = System.getProperty("opi", "opi");
        if (System.getProperty("settings") != null) try (InputStream in = Files.newInputStream(Path.of(System.getProperty("settings")))) { PropertyPreferenceLoader.load(in); }
        final Logger top = Logger.getLogger("");
        for (final Handler h : top.getHandlers()) h.setLevel(Level.OFF);
        top.addHandler(new Problems());
        // At INFO, Phoebus prints the variables of every script before it runs, which can fail while another one changes them.
        top.setLevel(Level.WARNING);

        // Phoebus looks for its plug-ins once, with the class loader of whoever comes first: be the first.
        new HeadlessToolkit(null).stop();
        Class.forName("org.csstudio.display.builder.runtime.ActionUtil");
        // All scripts share one Python output. Closing a display interrupts its scripts, and an interrupt in a "print" would
        // close the usual output for all others. This one stays open. ENGINE_PRINT=true sends it to the log.
        Class.forName("org.csstudio.display.builder.runtime.script.internal.JythonScriptSupport");
        final Writer print = "true".equals(System.getenv("ENGINE_PRINT")) ? new OutputStreamWriter(System.err, StandardCharsets.UTF_8) : Writer.nullWriter();
        org.python.core.Py.getSystemState().stdout = new org.python.core.PyFileWriter(print);
        org.python.core.Py.getSystemState().stderr = new org.python.core.PyFileWriter(print);

        if (args.length > 1 && args[1].equals("--warm-up")) { warmUp(root); System.exit(0); }

        final byte[] key = System.getenv("ENGINE_WORKER_KEY").getBytes(StandardCharsets.UTF_8);
        final HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        Http.on(http, "/session", key, x -> session(x, root, opi));
        Http.on(http, "/act", key, x -> {
            final Map<?, ?> m = Session.JSON.readValue(Http.body(x), Map.class);
            if ("close".equals(m.get("do"))) {
                final Object tag = m.get("tag");
                Session.ALL.values().stream().filter(o -> tag != null && tag.equals(o.tag)).forEach(o -> o.out.add(Session.END));
                Http.json(x, 200, Map.of("ok", true));
                return;
            }
            final Session s = Session.ALL.get(String.valueOf(m.get("session")));
            if (s == null) { Http.json(x, 404, Map.of("error", "This display is not open any more")); return; }
            s.act(m);
            Http.json(x, 200, Map.of("ok", true));
        });
        Http.on(http, "/status", key, x -> {
            final Runtime rt = Runtime.getRuntime();
            Http.json(x, 200, Map.of("displays", Session.ALL.size(), "widgets", Session.ALL.values().stream().mapToInt(Session::size).sum(), "pvs", PvwsSource.get().count(), "pvsConnected", PvwsSource.get().connected(),
                "heapMB", (rt.totalMemory() - rt.freeMemory()) >> 20, "threads", Thread.activeCount(), "refusedWrites", PvwsSource.refused.get()));
        });
        http.start();
        System.out.println("PORT " + http.getAddress().getPort());
        System.out.flush();
        while (System.in.read() >= 0) { }
        System.exit(0);
    }

    /** Opens one display, so that Java can note which classes it takes (Dockerfile). */
    private static void warmUp(final Path root) throws Exception {
        final Session s = new Session(root, "opi/warmup.bob", Map.of());
        for (int i = 0; i < 300; i++) {
            final Map<String, Object> m = s.out.poll(100, TimeUnit.MILLISECONDS);
            if (m != null && String.valueOf(m).contains("live_rows")) { System.out.println("Warm-up done"); s.close(); return; }
        }
        throw new IllegalStateException("The warm-up display did not run its script");
    }

    private static void session(final HttpExchange x, final Path root, final String opi) throws Exception {
        final Map<?, ?> m = Session.JSON.readValue(Http.body(x), Map.class);
        final Session.Opened known = m.get("key") == null ? null : Session.OPENED.get(String.valueOf(m.get("key")));
        final Map<String, String> macros = new TreeMap<>();
        if (known != null) macros.putAll(known.macros());
        else if (m.get("macros") instanceof Map<?, ?> given) given.forEach((k, v) -> macros.put(String.valueOf(k), String.valueOf(v)));
        final String file = known != null ? known.file() : String.valueOf(m.get("file")).replaceFirst("^/+", "");
        String wrong = known != null ? null : checkMacros(macros);
        if (wrong == null) wrong = checkFile(root, opi, file);
        if (wrong != null) { Http.json(x, 400, Map.of("error", wrong)); return; }
        if (Session.ALL.size() >= MAX_DISPLAYS) { Http.json(x, 429, Map.of("error", "No more than " + MAX_DISPLAYS + " displays at a time: close one first")); return; }
        final Session s;
        try { s = new Session(root, file, macros); } catch (final Exception ex) { System.err.println("open " + file + ": " + ex); Http.json(x, 422, Map.of("error", "Cannot open " + file + ": " + ex.getMessage())); return; }
        s.tag = m.get("tag");
        try {
            x.getResponseHeaders().set("Content-Type", "application/x-ndjson");
            x.sendResponseHeaders(200, 0);
            try (OutputStream o = x.getResponseBody()) {
                line(o, Map.of("t", "session", "id", s.id, "file", file));
                while (true) {
                    final Map<String, Object> next = s.out.poll(5, TimeUnit.SECONDS);
                    if (next == Session.END) break;
                    line(o, next == null ? Map.of("t", "alive") : next);
                }
            }
        } catch (final IOException gone) { /* the browser closed the display */ } finally { s.close(); }
    }
    private static void line(final OutputStream o, final Object m) throws IOException { o.write(Session.JSON.writeValueAsBytes(m)); o.write('\n'); o.flush(); }

    /** What went wrong in scripts, for the people at the display. */
    static class Problems extends Handler {
        @Override public void publish(final LogRecord r) {
            if (r.getLevel().intValue() < Level.WARNING.intValue()) return;
            String t = String.valueOf(r.getMessage());
            if (r.getParameters() != null) try { t = java.text.MessageFormat.format(t, r.getParameters()); } catch (final Exception ignored) { }
            Throwable cause = r.getThrown();
            while (cause != null && cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            if (cause != null) t += ": " + cause.toString().strip();
            System.err.println(t);
            // Lists built by a script pass through a state in which macros are missing.
            if (t.contains("not fully resolved") || !t.contains("cript") && !t.contains("embedded display")) return;
            t = t.replaceAll("\\s+", " ").replaceAll("(/[\\w.\\-]+)+/(opi/)", "$2");
            if (t.length() > 400) t = t.substring(0, 120) + " … " + t.substring(t.length() - 270);
            Session.problem(t);
        }
        @Override public void flush() { }
        @Override public void close() { }
    }
}
