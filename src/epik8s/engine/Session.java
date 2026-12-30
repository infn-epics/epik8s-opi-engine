package epik8s.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.reactivex.rxjava3.disposables.Disposable;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.*;
import org.csstudio.display.builder.model.*;
import org.csstudio.display.builder.model.persist.*;
import org.csstudio.display.builder.model.properties.*;
import org.csstudio.display.builder.model.widgets.*;
import org.csstudio.display.builder.runtime.*;
import org.epics.util.array.*;
import org.epics.vtype.*;
import org.phoebus.framework.macros.*;
import org.phoebus.pv.*;
import org.phoebus.ui.color.WidgetColor;

/**
 * One open display: runs in Phoebus, is shown in a browser. Everything the browser needs goes through {@link #out} as
 * one JSON object per message: the display as a plain display file, the widgets that changed, local PVs, questions.
 */
public class Session {
    static final ObjectMapper JSON = PvwsSource.JSON;
    static final Map<String, Session> ALL = new ConcurrentHashMap<>();
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final ScheduledExecutorService FLUSH = Executors.newScheduledThreadPool(2, r -> { final Thread t = new Thread(r, "Flush"); t.setDaemon(true); return t; });
    private static final int MAX_QUEUE = 2000;
    private static final String WIDGET_ID = "_engine_id", TEXT = "_engine_text";
    /** Displays this process opened from a script or button, with the macros they were given. */
    static final Map<String, Opened> OPENED = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(final Map.Entry<String, Opened> e) { return size() > 500; }
    });
    record Opened(String file, Map<String, String> macros) { }

    /** Put into {@link #out} to end the session. */
    static final Map<String, Object> END = Map.of("t", "end");

    volatile Object tag;
    final String id = UUID.randomUUID().toString();
    final LinkedBlockingQueue<Map<String, Object>> out = new LinkedBlockingQueue<>();
    private final Map<Integer, Widget> widgets = new ConcurrentHashMap<>();
    private final Set<Widget> dirty = ConcurrentHashMap.newKeySet();
    private final Map<Integer, CompletableFuture<String>> questions = new ConcurrentHashMap<>();
    private final Map<String, Local> locals = new ConcurrentHashMap<>();
    private final HeadlessToolkit toolkit = new HeadlessToolkit(this);
    private final ScheduledFuture<?> flusher;
    private final Path root;
    private volatile DisplayModel model;
    private volatile long firstStructure, lastStructure;
    private volatile boolean closed;
    private record Local(PV pv, Disposable sub) { }

    Session(final Path root, final String file, final Map<String, String> macros) throws Exception {
        this.root = root;
        model = ModelLoader.resolveAndLoadModel(null, root.resolve(file).toString());
        final Macros given = new Macros();
        for (final var e : macros.entrySet()) given.add(e.getKey(), e.getValue());
        // Each open display has its own DID, so that loc://x$(DID) is not shared between two copies.
        given.add("DID", "DP" + Long.toString(System.nanoTime(), 36));
        given.add("DNAME", file.replaceAll(".*/|\\.bob$", ""));
        model.expandMacros(given);
        RuntimeUtil.hookRepresentationListener(toolkit);
        structure();
        ALL.put(id, this);
        toolkit.submit(() -> { toolkit.representModel(HeadlessToolkit.PARENT, model); return null; }).get(60, TimeUnit.SECONDS);
        RuntimeUtil.startRuntime(model);
        flusher = FLUSH.scheduleWithFixedDelay(this::flush, 100, 100, TimeUnit.MILLISECONDS);
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        ALL.remove(id);
        flusher.cancel(false);
        questions.values().forEach(q -> q.complete(null));
        try { RuntimeUtil.stopRuntime(model); Representations.releaseLeftovers(model); } catch (final Throwable ex) { System.err.println("stop: " + ex); }
        try { toolkit.submit(() -> { toolkit.disposeRepresentation(model); model.dispose(); return null; }).get(20, TimeUnit.SECONDS); } catch (final Throwable ex) { System.err.println("dispose: " + ex); }
        locals.values().forEach(l -> { l.sub.dispose(); PVPool.releasePV(l.pv); });
        toolkit.stop();
    }

    // ── What happens in the display ──

    void added(final Widget w) { final int n = IDS.incrementAndGet(); w.setUserData(WIDGET_ID, n); widgets.put(n, w); structure(); }
    void removed(final Widget w) { final Integer n = w.getUserData(WIDGET_ID); if (n != null) widgets.remove(n); dirty.remove(w); structure(); }
    void structure() { lastStructure = System.currentTimeMillis(); if (firstStructure == 0) firstStructure = lastStructure; }
    void changed(final Widget w, final WidgetProperty<?> p) {
        final boolean table = w instanceof TableWidget && Set.of("pv_value", "cell_colors").contains(p.getName());
        if (p.getCategory() != WidgetPropertyCategory.RUNTIME || table || p.getName().equals("pv_value") && overridden(w, p.getValue())) dirty.add(w);
    }

    /** Some scripts replace the value a widget shows, for instance by one in other units. The browser reads the PV itself and must be told. */
    private static boolean overridden(final Widget w, final Object value) {
        if (!(value instanceof VString text)) return false;
        final WidgetRuntime<Widget> runtime = RuntimeUtil.getRuntime(w);
        final var pv = runtime == null ? null : runtime.getPrimaryPV().orElse(null);
        if (pv != null && pv.read() instanceof VString) return false;
        w.setUserData(TEXT, text.getValue());
        return true;
    }

    void send(final String type, final Object... pairs) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", type);
        for (int i = 0; i < pairs.length; i += 2) if (pairs[i + 1] != null) m.put((String) pairs[i], pairs[i + 1]);
        // A browser that does not keep up gets the whole display again instead of every step.
        if (out.size() > MAX_QUEUE) { out.removeIf(x -> Set.of("widgets", "pv", "display").contains(x.get("t"))); structure(); locals.values().forEach(l -> local(l.pv, l.pv.read())); }
        out.add(m);
    }
    /** Phoebus does not say which display a message is about, so all displays of this user get it, once each. */
    static void problem(final String text) { ALL.values().forEach(s -> { if (s.told.size() < 200 && s.told.add(text)) s.send("problem", "text", text); }); }
    private final Set<String> told = ConcurrentHashMap.newKeySet();

    /** Blocks the script, as the desktop dialog does, until somebody answers. No answer counts as "Cancel". */
    String ask(final String kind, final String text, final List<String> options, final String initial) {
        if (closed) return null;
        final int n = IDS.incrementAndGet();
        final CompletableFuture<String> answer = new CompletableFuture<>();
        questions.put(n, answer);
        send("ask", "id", n, "kind", kind, "text", String.valueOf(text), "options", options, "initial", initial);
        try { return answer.get(15, TimeUnit.MINUTES); } catch (final Exception ex) { return null; } finally { questions.remove(n); send("asked", "id", n); }
    }

    /** `file` as seen from the repository, or null when it is somewhere else. */
    String inside(final String file) {
        try {
            final Path p = Path.of(file).toRealPath();
            return p.startsWith(root) ? root.relativize(p).toString().replace('\\', '/') : null;
        } catch (final Exception ex) { return null; }
    }

    void open(final String file, final String target, final Macros macros, final String title) {
        final String path = inside(file);
        if (path == null || !path.endsWith(".bob")) { send("toast", "text", "Display not found: " + file.replaceAll(".*/", "")); return; }
        final Map<String, String> values = new TreeMap<>();
        for (final String n : macros.getNames()) if (!n.equals("DID") && !n.equals("DNAME")) try { values.put(n, macros.getValue(n)); } catch (final Exception ignored) { }
        final String key = UUID.randomUUID().toString();
        OPENED.put(key, new Opened(path, values));
        send("open", "file", path, "macros", values, "target", target, "title", title, "key", key);
    }

    // ── What the browser asks for ──

    void act(final Map<?, ?> m) throws Exception {
        final String kind = String.valueOf(m.get("do"));
        if (kind.equals("answer")) { final var q = questions.get(((Number) m.get("id")).intValue()); if (q != null) q.complete(m.get("value") == null ? null : String.valueOf(m.get("value"))); return; }
        final Widget w = widgets.get(((Number) m.get("widget")).intValue());
        if (w == null) return;   // it changed meanwhile
        final boolean enabled = w.checkProperty("enabled").map(p -> Boolean.TRUE.equals(p.getValue())).orElse(true);
        switch (kind) {
            case "click" -> {
                if (!enabled) return;
                final var all = w.propActions().getValue();
                final var pick = m.get("action") == null ? all.getActions() : List.of(all.getActions().get(((Number) m.get("action")).intValue()));
                RuntimeUtil.getExecutor().submit(() -> { if (confirmed(w, true)) pick.forEach(a -> toolkit.fireAction(w, a)); });
            }
            case "write" -> {
                if (!enabled) return;
                final Object v = m.get("value") instanceof List<?> l ? l.stream().mapToDouble(x -> ((Number) x).doubleValue()).toArray() : m.get("value");
                RuntimeUtil.getExecutor().submit(() -> { if (confirmed(w, !Boolean.FALSE.equals(m.get("ask")))) toolkit.fireWrite(w, v); });
            }
            case "tab" -> w.setPropertyValue("active_tab", ((Number) m.get("value")).intValue());
            case "select" -> { if (w instanceof TableWidget t) select(t, (List<?>) m.get("rows"), ((Number) m.get("column")).intValue()); }
            default -> throw new IllegalArgumentException("Unknown request");
        }
    }

    /** Passwords are compared here and never sent. `ask` is false for the half of a button's push and release that needs no question. */
    private boolean confirmed(final Widget w, final boolean ask) {
        final Object when = w.checkProperty("show_confirm_dialog").or(() -> w.checkProperty("confirm_dialog")).map(WidgetProperty::getValue).orElse(null);
        if (when == null || Boolean.FALSE.equals(when) || when instanceof Enum<?> e && (e.ordinal() == 0 || !ask && e.ordinal() > 1)) return true;
        final String text = String.valueOf(w.checkProperty("confirm_message").map(WidgetProperty::getValue).orElse("Are you sure?"));
        final String password = String.valueOf(w.checkProperty("password").map(WidgetProperty::getValue).orElse(""));
        if (!password.isEmpty()) {
            if (toolkit.showPasswordDialog(w, text, password) != null) return true;
            send("toast", "text", "Not confirmed: wrong or no password");
            return false;
        }
        return toolkit.showConfirmationDialog(w, text);
    }

    private static void select(final TableWidget t, final List<?> picked, final int column) {
        final List<List<String>> data = t.getValue();
        final List<String> headers = t.getHeaders();
        final int[] rows = picked.stream().mapToInt(x -> ((Number) x).intValue()).filter(r -> r >= 0 && r < data.size()).sorted().distinct().toArray();
        final boolean whole = Boolean.TRUE.equals(t.getPropertyValue("row_selection_mode"));
        final int[] cols = new int[rows.length];
        Arrays.fill(cols, whole ? 0 : Math.max(0, Math.min(column, headers.size() - 1)));
        final List<List<String>> columns = new ArrayList<>();
        for (int c = 0; c < headers.size(); c++) {
            final List<String> cells = new ArrayList<>();
            for (final int r : rows) cells.add(c < data.get(r).size() ? String.valueOf(data.get(r).get(c)) : "");
            columns.add(cells);
        }
        // The layout of the desktop version: row, column, then the cells of that row.
        final List<String> names = new ArrayList<>(List.of("Row", "Column"));
        final List<Class<?>> types = new ArrayList<>(List.of(Integer.TYPE, Integer.TYPE));
        final List<Object> values = new ArrayList<>(List.of(ArrayInteger.of(rows), ArrayInteger.of(cols)));
        for (int c = 0; c < headers.size(); c++) { names.add(headers.get(c)); types.add(ListNumber.class); values.add(columns.get(c)); }
        t.runtimePropSelection().setValue(VTable.of(types, names, values));
    }

    // ── To the browser ──

    private void flush() {
        try {
            final long now = System.currentTimeMillis();
            if (firstStructure > 0) {
                // Lists are built one widget at a time: wait for a pause, but not for ever.
                if (now - lastStructure < 150 && now - firstStructure < 1500) return;
                firstStructure = 0;
                dirty.clear();
                final String xml = asDisplay();
                send("display", "title", model.getDisplayName(), "xml", xml);
                watch(xml);
            } else if (!dirty.isEmpty()) {
                final List<Map<String, Object>> list = new ArrayList<>();
                for (final Widget w : List.copyOf(dirty)) {
                    dirty.remove(w);
                    if (w == model) { structure(); return; }
                    final Integer n = w.getUserData(WIDGET_ID);
                    if (n != null && widgets.containsKey(n)) list.add(Map.of("id", n, "xml", open(w) + "</widget>"));
                }
                if (list.isEmpty()) return;
                send("widgets", "list", list);
                list.forEach(x -> watch((String) x.get("xml")));
            }
        } catch (final Throwable ex) { System.err.println("flush: " + ex); }
    }

    private static final Pattern LOCAL = Pattern.compile("loc://[^<>()&\"'\\s`]+");

    /** Follow the local PVs a display mentions: they exist only in this process. */
    private void watch(final String xml) {
        final Matcher m = LOCAL.matcher(xml);
        while (m.find()) {
            final String name = m.group();
            if (locals.containsKey(name) || name.contains("$")) continue;
            // Only those that a widget or script created: here the type and first value are not known.
            if (!inUse(name)) { structureLater(); continue; }
            try {
                final PV pv = PVPool.getPV(name);
                locals.put(name, new Local(pv, pv.onValueEvent().throttleLatest(80, TimeUnit.MILLISECONDS).subscribe(v -> local(pv, v))));
            } catch (final Exception ex) { System.err.println("local PV " + name + ": " + ex); }
        }
    }
    /** Phoebus hands out its list of PVs while others change it: try again when that happens. */
    private static boolean inUse(final String name) {
        for (int i = 0; i < 20; i++) try { return PVPool.getPVReferences().stream().anyMatch(r -> r.getEntry().getName().equals(name)); } catch (final ConcurrentModificationException ex) { Thread.onSpinWait(); }
        return false;
    }
    private final AtomicInteger later = new AtomicInteger();
    private void structureLater() {
        if (later.get() > 5) return;
        FLUSH.schedule(() -> { if (!closed) try { watch(asDisplay()); } catch (final Exception ignored) { } }, 500L * later.incrementAndGet(), TimeUnit.MILLISECONDS);
    }
    private void local(final PV pv, final org.epics.vtype.VType v) { send("pv", "name", pv.getName(), "v", Values.encode(v)); }

    private static String relative(final Path root, final DisplayModel m) {
        final String f = m.getUserData(DisplayModel.USER_DATA_INPUT_FILE);
        try { return f == null ? "" : root.relativize(Path.of(f).toRealPath()).toString().replace('\\', '/'); } catch (final Exception ex) { return ""; }
    }

    private String asDisplay() throws Exception {
        final StringBuilder x = new StringBuilder("<display version=\"2.0.0\">").append(props(model, Set.of("scripts", "rules", "macros", "actions")));
        x.append("<live_path>").append(esc(relative(root, model))).append("</live_path>");
        for (final Widget w : model.runtimeChildren().getValue()) write(x, w);
        return x.append("</display>").toString();
    }

    private String open(final Widget w) throws Exception {
        final StringBuilder x = new StringBuilder("<widget type=\"").append(w.getType()).append("\" version=\"").append(w.getVersion()).append("\" id=\"").append((Object) w.getUserData(WIDGET_ID)).append("\">");
        x.append(props(w, w instanceof TabsWidget ? Set.of("scripts", "rules", "macros", "password", "tabs") : Set.of("scripts", "rules", "macros", "password")));
        final DisplayModel m = Representations.contentOf(w);
        if (m != null) x.append("<live_path>").append(esc(relative(root, m))).append("</live_path><live_width>").append(m.propWidth().getValue()).append("</live_width><live_height>").append(m.propHeight().getValue()).append("</live_height><live_background>")
            .append(color(m.propBackgroundColor().getValue())).append("</live_background>");
        final String text = w.getUserData(TEXT);
        if (text != null) x.append("<live_text>").append(esc(text)).append("</live_text>");
        if (w instanceof TableWidget t && t.runtimeValue().getValue() instanceof List) {
            x.append("<live_rows>").append(esc(JSON.writeValueAsString(t.getValue()))).append("</live_rows>");
            final Object colors = t.getPropertyValue("cell_colors");
            if (colors instanceof List<?> rows) x.append("<live_colors>").append(esc(JSON.writeValueAsString(rows.stream().map(r -> r instanceof List<?> cells ? cells.stream().map(c -> c instanceof WidgetColor k ? "rgb(" + k.getRed() + "," + k.getGreen() + "," + k.getBlue() + ")" : null).toList() : null).toList()))).append("</live_colors>");
        }
        return x.toString();
    }
    private static String color(final WidgetColor c) { return "<color red=\"" + c.getRed() + "\" green=\"" + c.getGreen() + "\" blue=\"" + c.getBlue() + "\" alpha=\"" + c.getAlpha() + "\"/>"; }

    private void write(final StringBuilder x, final Widget w) {
        if (w.getUserData(WIDGET_ID) == null) return;   // not represented yet; it will announce itself
        final int from = x.length();
        try {
            x.append(open(w));
            final DisplayModel m = Representations.contentOf(w);
            if (m != null) for (final Widget c : m.runtimeChildren().getValue()) write(x, c);
            else if (w instanceof TabsWidget t) {
                x.append("<tabs>");
                for (final var tab : t.propTabs().getValue()) {
                    x.append("<tab><name>").append(esc(tab.name().getValue())).append("</name><children>");
                    for (final Widget c : tab.children().getValue()) write(x, c);
                    x.append("</children></tab>");
                }
                x.append("</tabs>");
            } else { final ChildrenProperty c = ChildrenProperty.getChildren(w); if (c != null) for (final Widget k : c.getValue()) write(x, k); }
            x.append("</widget>\n");
        } catch (final Exception ex) { x.setLength(from); System.err.println("write " + w + ": " + ex); }
    }

    private static final Pattern WITH_MACRO = Pattern.compile("[^<>]*\\$[^<>]*");

    /** Properties as in a display file, macros replaced. */
    private static String props(final Widget w, final Set<String> skip) throws Exception {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ModelWriter writer = new ModelWriter(bytes)) {
            for (final WidgetProperty<?> p : w.getProperties())
                if (p.getCategory() != WidgetPropertyCategory.RUNTIME && !p.isReadonly() && !skip.contains(p.getName()) && !p.isDefaultValue()) writer.writeProperty(p);
        }
        String xml = bytes.toString(StandardCharsets.UTF_8);
        final int at = xml.indexOf('>', xml.indexOf("<display")) + 1, end = xml.lastIndexOf("</display>");
        xml = end > at ? xml.substring(at, end).strip() : "";
        if (!xml.contains("$")) return xml;
        final MacroValueProvider macros = w.getMacrosOrProperties();
        // One text at a time: Phoebus gives up on a text with many macros. One that cannot be replaced stays as written.
        return WITH_MACRO.matcher(xml).replaceAll(m -> {
            String text = m.group();
            try { text = MacroHandler.replace(name -> { final String v = macros.getValue(name); return v == null ? null : esc(v); }, text); } catch (final Exception recursive) { /* as written */ }
            return Matcher.quoteReplacement(text);
        });
    }
    static String esc(final String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }

    int size() { return widgets.size(); }
}
