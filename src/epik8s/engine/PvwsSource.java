package epik8s.engine;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import org.epics.util.array.*;
import org.epics.util.stats.Range;
import org.epics.util.text.NumberFormats;
import org.epics.vtype.*;
import org.phoebus.pv.*;

/**
 * Values of the real PVs, read from the PV web service of the beamline. It can only read: the two messages sent are
 * "subscribe" and "clear", and a write ends in {@link ReadOnlyPV#write}. The EPICS network libraries are not on the
 * class path at all (see run.sh).
 */
public final class PvwsSource implements WebSocket.Listener {
    static final ObjectMapper JSON = new ObjectMapper();
    static final java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
    private static final PvwsSource INSTANCE = new PvwsSource();
    private final Map<String, Set<ReadOnlyPV>> pvs = new ConcurrentHashMap<>();
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(r -> { final Thread t = new Thread(r, "PVWS"); t.setDaemon(true); return t; });
    private final StringBuilder part = new StringBuilder();
    private volatile WebSocket socket;

    static PvwsSource get() { return INSTANCE; }
    int count() { return pvs.size(); }
    long connected() { return pvs.values().stream().flatMap(Set::stream).filter(p -> !PV.isDisconnected(p.read())).count(); }

    private PvwsSource() { io.execute(this::connect); }

    private void connect() {
        try {
            socket = HttpClient.newHttpClient().newWebSocketBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).buildAsync(URI.create(System.getProperty("pvws")), this).get(15, TimeUnit.SECONDS);
            if (!pvs.isEmpty()) send("subscribe", pvs.keySet());
        } catch (final Exception ex) {
            System.err.println("PVWS: " + ex);
            io.schedule(this::connect, 3, TimeUnit.SECONDS);
        }
    }

    private void send(final String type, final Collection<String> names) {
        if (!type.equals("subscribe") && !type.equals("clear")) throw new IllegalArgumentException(type);
        final ObjectNode m = JSON.createObjectNode().put("type", type);
        final var list = m.putArray("pvs");
        names.forEach(list::add);
        try { if (socket != null) socket.sendText(m.toString(), true).get(10, TimeUnit.SECONDS); } catch (final Exception ex) { System.err.println("PVWS: " + ex); }
    }

    void add(final String name, final ReadOnlyPV pv) {
        final boolean first = pvs.computeIfAbsent(name, n -> ConcurrentHashMap.newKeySet()).add(pv) && pvs.get(name).size() == 1;
        if (first) io.execute(() -> send("subscribe", List.of(name)));
    }

    void remove(final String name, final ReadOnlyPV pv) {
        final var set = pvs.get(name);
        if (set == null) return;
        set.remove(pv);
        if (set.isEmpty() && pvs.remove(name, set)) io.execute(() -> send("clear", List.of(name)));
    }

    @Override public CompletionStage<?> onText(final WebSocket ws, final CharSequence data, final boolean last) {
        part.append(data);
        if (last) {
            try {
                final JsonNode m = JSON.readTree(part.toString());
                if ("update".equals(m.path("type").asText())) for (final ReadOnlyPV pv : pvs.getOrDefault(m.path("pv").asText(), Set.of())) pv.update(m);
            } catch (final Exception ex) { System.err.println("PVWS message: " + ex); }
            part.setLength(0);
        }
        ws.request(1);
        return null;
    }
    private void lost() {
        socket = null;
        pvs.values().forEach(s -> s.forEach(ReadOnlyPV::lost));
        io.schedule(this::connect, 3, TimeUnit.SECONDS);
    }
    @Override public CompletionStage<?> onClose(final WebSocket ws, final int code, final String reason) { lost(); return null; }
    @Override public void onError(final WebSocket ws, final Throwable error) { lost(); }

    static final class ReadOnlyPV extends PV {
        private final String base;
        private final ObjectNode state = JSON.createObjectNode();   // updates carry only what changed

        ReadOnlyPV(final String name, final String base) {
            super(name);
            this.base = base;
            notifyListenersOfDisconnect();
            notifyListenersOfPermissions(true);
            get().add(base, this);
        }

        @Override public void write(final Object value) throws Exception {
            refused.incrementAndGet();
            throw new Exception("Displays that run on the server are read-only: " + getName() + " was not written");
        }
        @Override protected void close() { get().remove(base, this); }
        void lost() { notifyListenersOfDisconnect(); }

        synchronized void update(final JsonNode m) {
            for (final String f : new String[] { "value", "text", "b64dbl", "b64flt", "b64int", "b64srt", "b64byt" }) if (m.has(f)) for (final String g : new String[] { "value", "text", "b64dbl", "b64flt", "b64int", "b64srt", "b64byt" }) state.remove(g);
            state.setAll((ObjectNode) m);
            final VType v = decode();
            if (v != null) notifyListenersOfValue(v); else notifyListenersOfDisconnect();
        }

        private VType decode() {
            final String sev = state.path("severity").asText("NONE");
            if (sev.equals("UNDEFINED") && !state.has("value") && !state.has("text")) return null;
            final Alarm alarm = Alarm.of(AlarmSeverity.valueOf(sev), AlarmStatus.NONE, sev);
            final Time time = Time.now();
            final int prec = state.path("precision").asInt(-1);
            final Display display = Display.of(range("min", "max"), range("warn_low", "warn_high"), range("alarm_low", "alarm_high"), range("min", "max"),
                    state.path("units").asText(""), prec >= 0 ? NumberFormats.precisionFormat(prec) : NumberFormats.toStringFormat());
            if (state.has("b64dbl")) return VNumberArray.of(ArrayDouble.of(doubles(8)), alarm, time, display);
            if (state.has("b64flt")) { final FloatBuffer b = bytes("b64flt").asFloatBuffer(); final double[] d = new double[b.remaining()]; for (int i = 0; i < d.length; i++) d[i] = b.get(i); return VNumberArray.of(ArrayDouble.of(d), alarm, time, display); }
            if (state.has("b64int")) { final IntBuffer b = bytes("b64int").asIntBuffer(); final int[] d = new int[b.remaining()]; b.get(d); return VNumberArray.of(ArrayInteger.of(d), alarm, time, display); }
            if (state.has("b64srt")) { final ShortBuffer b = bytes("b64srt").asShortBuffer(); final short[] d = new short[b.remaining()]; b.get(d); return VNumberArray.of(ArrayShort.of(d), alarm, time, display); }
            if (state.has("b64byt")) { final ByteBuffer b = bytes("b64byt"); final byte[] d = new byte[b.remaining()]; b.get(d); return VNumberArray.of(ArrayByte.of(d), alarm, time, display); }
            final JsonNode v = state.get("value");
            if (state.has("labels") && v != null && v.isNumber()) {
                final List<String> labels = new ArrayList<>();
                state.get("labels").forEach(l -> labels.add(l.asText()));
                if (v.asInt() >= 0 && v.asInt() < labels.size()) return VEnum.of(v.asInt(), EnumDisplay.of(labels), alarm, time);
            }
            if (v != null && v.isNumber()) return v.isIntegralNumber() && !"VDouble".equals(state.path("vtype").asText()) ? VInt.of(v.asInt(), alarm, time, display) : VDouble.of(v.asDouble(), alarm, time, display);
            if (v != null && v.isArray()) { final List<String> l = new ArrayList<>(); v.forEach(x -> l.add(x.asText())); return VStringArray.of(l, alarm, time); }
            if (state.has("text")) return VString.of(state.get("text").asText(), alarm, time);
            return v != null && v.isTextual() ? (v.asText().equals("NaN") ? VDouble.of(Double.NaN, alarm, time, display) : VString.of(v.asText(), alarm, time)) : null;
        }
        private Range range(final String lo, final String hi) { return state.path(lo).isNumber() && state.path(hi).isNumber() ? Range.of(state.get(lo).asDouble(), state.get(hi).asDouble()) : Range.undefined(); }
        private ByteBuffer bytes(final String f) { return ByteBuffer.wrap(Base64.getDecoder().decode(state.get(f).asText())).order(ByteOrder.LITTLE_ENDIAN); }
        private double[] doubles(final int n) { final DoubleBuffer b = bytes("b64dbl").asDoubleBuffer(); final double[] d = new double[b.remaining()]; b.get(d); return d; }
    }

    public static class Ca implements PVFactory {
        @Override public String getType() { return "ca"; }
        @Override public PV createPV(final String name, final String base) { return new ReadOnlyPV(name, base); }
    }
    public static class Pva implements PVFactory {
        @Override public String getType() { return "pva"; }
        @Override public PV createPV(final String name, final String base) { return new ReadOnlyPV(name, "pva://" + base); }
    }
}
