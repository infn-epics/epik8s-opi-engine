package epik8s.engine;

import java.util.*;
import org.epics.util.array.ListNumber;
import org.epics.vtype.*;
import org.phoebus.pv.PV;

/** PV values in the form the dashboard's PV store uses. */
final class Values {
    private Values() { }

    static Map<String, Object> encode(final VType v) {
        final Map<String, Object> m = new LinkedHashMap<>();
        final boolean on = !PV.isDisconnected(v);
        m.put("connected", on);
        m.put("severity", on ? Alarm.alarmOf(v).getSeverity().name() : "UNDEFINED");
        if (!on) return m;
        if (v instanceof VEnum e) { m.put("vtype", "VEnum"); m.put("value", e.getIndex()); m.put("labels", e.getDisplay().getChoices()); }
        else if (v instanceof VString s) { m.put("vtype", "VString"); m.put("text", s.getValue()); }
        else if (v instanceof VBoolean b) { m.put("vtype", "VInt"); m.put("value", b.getValue() ? 1 : 0); }
        else if (v instanceof VNumber n) { m.put("vtype", v instanceof VDouble || v instanceof VFloat ? "VDouble" : "VInt"); final double d = n.getValue().doubleValue(); if (Double.isFinite(d)) m.put("value", n.getValue()); else { m.put("value", null); m.put("nan", true); } }
        else if (v instanceof VNumberArray a) { m.put("vtype", "VArray"); final ListNumber l = a.getData(); final List<Object> x = new ArrayList<>(l.size()); for (int i = 0; i < l.size(); i++) x.add(Double.isFinite(l.getDouble(i)) ? l.getDouble(i) : null); m.put("value", x); }
        else if (v instanceof VStringArray a) { m.put("vtype", "VArray"); m.put("value", a.getData()); }
        else m.put("vtype", v.getClass().getSimpleName().replaceFirst("^I", ""));
        return m;
    }
}
