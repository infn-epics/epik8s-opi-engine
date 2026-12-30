package epik8s.engine;

import static org.csstudio.display.builder.representation.EmbeddedDisplayRepresentationUtil.checkCompletion;
import static org.csstudio.display.builder.representation.EmbeddedDisplayRepresentationUtil.loadDisplayModel;

import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.csstudio.display.builder.model.*;
import org.csstudio.display.builder.model.persist.*;
import org.csstudio.display.builder.model.properties.*;
import org.csstudio.display.builder.model.widgets.*;
import org.csstudio.display.builder.representation.*;
import org.csstudio.display.builder.representation.EmbeddedDisplayRepresentationUtil.DisplayAndGroup;
import org.csstudio.display.builder.representation.spi.WidgetRepresentationsService;
import org.csstudio.display.builder.runtime.*;
import org.csstudio.display.builder.runtime.pv.*;

/** One stand-in for every widget type; displays inside displays are loaded as the desktop version does. */
public class Representations implements WidgetRepresentationsService {
    @Override @SuppressWarnings({ "unchecked", "rawtypes" })
    public <TWP, TW> Map<WidgetDescriptor, WidgetRepresentationFactory<TWP, TW>> getWidgetRepresentationFactories() {
        final Map map = new HashMap();
        for (final WidgetDescriptor d : WidgetFactory.getInstance().getWidgetDescriptions()) map.put(d, (WidgetRepresentationFactory) Plain::new);
        map.put(EmbeddedDisplayWidget.WIDGET_DESCRIPTOR, (WidgetRepresentationFactory) Embedded::new);
        map.put(NavigationTabsWidget.WIDGET_DESCRIPTOR, (WidgetRepresentationFactory) Tabs::new);
        map.put(TabsWidget.WIDGET_DESCRIPTOR, (WidgetRepresentationFactory) Sheets::new);
        map.put(TemplateInstanceWidget.WIDGET_DESCRIPTOR, (WidgetRepresentationFactory) Template::new);
        return map;
    }

    /** The display shown inside a widget, if it shows one. */
    static DisplayModel contentOf(final Widget w) {
        if (w instanceof EmbeddedDisplayWidget e) return e.runtimePropEmbeddedModel().getValue();
        if (w instanceof NavigationTabsWidget n) return n.runtimePropEmbeddedModel().getValue();
        return w instanceof TemplateInstanceWidget t ? t.runtimePropEmbeddedModel().getValue() : null;
    }

    /**
     * PVs still held in a display that has been stopped. Phoebus opens a PV once per "write PV" action of a widget and closes
     * it once per name, so two actions on one PV leave it open, and with it the whole display in memory.
     */
    static void releaseLeftovers(final Widget w) {
        final WidgetRuntime<Widget> runtime = RuntimeUtil.getRuntime(w);
        if (runtime != null) for (final RuntimePV pv : List.copyOf(runtime.getPVs())) { runtime.removePV(pv); PVFactory.releasePV(pv); }
        final DisplayModel inside = contentOf(w);
        if (inside != null) releaseLeftovers(inside);
        if (w instanceof TabsWidget t) for (final var tab : t.propTabs().getValue()) tab.children().getValue().forEach(Representations::releaseLeftovers);
        final ChildrenProperty children = ChildrenProperty.getChildren(w);
        if (children != null) children.getValue().forEach(Representations::releaseLeftovers);
    }

    static class Plain extends WidgetRepresentation<Object, Object, Widget> {
        private final UntypedWidgetPropertyListener listener = (p, o, n) -> session().changed(model_widget, p);
        Session session() { return ((HeadlessToolkit) toolkit).session; }

        @Override public Object createComponents(final Object parent) throws Exception {
            session().added(model_widget);
            for (final WidgetProperty<?> p : model_widget.getProperties()) p.addUntypedPropertyListener(listener);
            started();
            return parent;
        }
        void started() throws Exception { }
        @Override public void updateChanges() { }
        @Override public void updateOrder() { session().structure(); }
        @Override public void dispose() {
            for (final WidgetProperty<?> p : model_widget.getProperties()) p.removePropertyListener(listener);
            session().removed(model_widget);
        }
    }

    /** Tabs with widgets of their own. Phoebus leaves representing what is in them to the widget, unlike in a group. */
    static class Sheets extends Plain {
        private final WidgetPropertyListener<List<Widget>> contents = (p, removed, added) -> { hide(removed); show(added); session().structure(); };
        private final WidgetPropertyListener<List<TabsWidget.TabItemProperty>> tabs = (p, removed, added) -> { close(removed); open(added); session().structure(); };
        private TabsWidget w() { return (TabsWidget) (Widget) model_widget; }

        @Override void started() { open(w().propTabs().getValue()); w().propTabs().addPropertyListener(tabs); }

        private void open(final List<TabsWidget.TabItemProperty> added) {
            if (added != null) for (final var tab : added) { show(tab.children().getValue()); tab.children().addPropertyListener(contents); }
        }
        private void close(final List<TabsWidget.TabItemProperty> removed) {
            if (removed != null) for (final var tab : removed) { tab.children().removePropertyListener(contents); hide(tab.children().getValue()); }
        }
        private void show(final List<Widget> added) { if (added != null) for (final Widget c : added) toolkit.execute(() -> toolkit.representWidget(HeadlessToolkit.PARENT, c)); }
        private void hide(final List<Widget> removed) { if (removed != null) for (final Widget c : removed) toolkit.execute(() -> toolkit.disposeWidget(c)); }

        /** At once, not in the queue: the queue ends with the display, and tabs inside tabs would keep all they hold. */
        @Override public void dispose() {
            w().propTabs().removePropertyListener(tabs);
            for (final var tab : w().propTabs().getValue()) {
                tab.children().removePropertyListener(contents);
                for (final Widget c : tab.children().getValue()) toolkit.disposeWidget(c);
            }
            super.dispose();
        }
    }

    /** Loads one display inside another; only the latest request counts. */
    static abstract class Holder extends Plain {
        private final AtomicReference<DisplayAndGroup> pending = new AtomicReference<>();
        private final AtomicReference<DisplayModel> active = new AtomicReference<>();
        private volatile boolean disposed;

        abstract DisplayAndGroup wanted();
        abstract WidgetProperty<DisplayModel> target();
        DisplayModel content(final DisplayModel loaded) throws Exception { return loaded; }

        void reload() {
            if (pending.getAndSet(wanted()) == null) RuntimeUtil.getExecutor().submit(this::load);
        }

        private synchronized void load() {
            final DisplayAndGroup handle = pending.getAndSet(null);
            if (handle == null || disposed) return;
            toolkit.onRepresentationStarted();
            try {
                final DisplayModel model = content(loadDisplayModel((VisibleWidget) model_widget, handle));
                target().setValue(null);
                final DisplayModel old = active.getAndSet(model);
                if (old != null) releaseLeftovers(old);
                if (old != null) checkCompletion(model_widget, toolkit.submit(() -> { toolkit.disposeRepresentation(old); return null; }), "timeout disposing");
                checkCompletion(model_widget, toolkit.submit(() -> { toolkit.representModel(HeadlessToolkit.PARENT, model); return null; }), "timeout representing");
                target().setValue(model);
                session().structure();
            } catch (final Exception ex) {
                Session.problem("Cannot load " + handle + ": " + ex.getMessage());
            } finally {
                toolkit.onRepresentationFinished();
            }
        }

        @Override public void dispose() {
            disposed = true;
            final DisplayModel old = active.getAndSet(null);
            if (old != null) { target().setValue(null); toolkit.disposeRepresentation(old); }
            super.dispose();
        }
    }

    static class Embedded extends Holder {
        private EmbeddedDisplayWidget w() { return (EmbeddedDisplayWidget) (Widget) model_widget; }
        @Override DisplayAndGroup wanted() { return new DisplayAndGroup(w().propFile().getValue(), w().propGroupName().getValue()); }
        @Override WidgetProperty<DisplayModel> target() { return w().runtimePropEmbeddedModel(); }
        @Override void started() {
            final UntypedWidgetPropertyListener l = (p, o, n) -> reload();
            w().propFile().addUntypedPropertyListener(l); w().propGroupName().addUntypedPropertyListener(l); w().propMacros().addUntypedPropertyListener(l);
            reload();
        }
    }

    static class Tabs extends Holder {
        private NavigationTabsWidget w() { return (NavigationTabsWidget) (Widget) model_widget; }
        @Override DisplayAndGroup wanted() {
            final var tabs = w().propTabs().getValue();
            final int i = Math.min(w().propActiveTab().getValue(), tabs.size() - 1);
            if (i < 0) return new DisplayAndGroup("", "");
            // The effective macros of the widget include those of the active tab, as in the desktop version.
            return new DisplayAndGroup(tabs.get(i).file().getValue(), tabs.get(i).group().getValue());
        }
        @Override WidgetProperty<DisplayModel> target() { return w().runtimePropEmbeddedModel(); }
        @Override void started() { w().propActiveTab().addUntypedPropertyListener((p, o, n) -> reload()); reload(); }
    }

    /** Copies of one display, each with its own macros, in rows or columns. */
    static class Template extends Holder {
        private TemplateInstanceWidget w() { return (TemplateInstanceWidget) (Widget) model_widget; }
        @Override DisplayAndGroup wanted() { return new DisplayAndGroup(w().propFile().getValue(), ""); }
        @Override WidgetProperty<DisplayModel> target() { return w().runtimePropEmbeddedModel(); }
        @Override void started() {
            final UntypedWidgetPropertyListener l = (p, o, n) -> reload();
            w().propFile().addUntypedPropertyListener(l); w().propInstances().addUntypedPropertyListener(l); w().propGap().addUntypedPropertyListener(l);
            w().propHorizontal().addUntypedPropertyListener(l); w().propWrapCount().addUntypedPropertyListener(l);
            reload();
        }
        @Override DisplayModel content(final DisplayModel one) throws Exception {
            final ByteArrayOutputStream xml = new ByteArrayOutputStream();
            try (ModelWriter writer = new ModelWriter(xml)) { writer.writeModel(one); }
            final DisplayModel all = new DisplayModel();
            all.setUserData(DisplayModel.USER_DATA_EMBEDDING_WIDGET, w());
            all.setUserData(DisplayModel.USER_DATA_INPUT_FILE, w().getDisplayModel().<String>getUserData(DisplayModel.USER_DATA_INPUT_FILE));
            final int width = one.propWidth().getValue(), height = one.propHeight().getValue(), gap = w().propGap().getValue();
            final int wrap = w().propWrapCount().getValue() > 0 ? w().propWrapCount().getValue() : Integer.MAX_VALUE;
            int i = 0, right = 0, bottom = 0;
            for (final TemplateInstanceWidget.InstanceProperty instance : w().propInstances().getValue()) {
                final int a = i % wrap, b = i / wrap, col = w().propHorizontal().getValue() ? a : b, row = w().propHorizontal().getValue() ? b : a;
                final GroupWidget box = new GroupWidget();
                box.propName().setValue("Instance " + i++);
                box.propStyle().setValue(GroupWidget.Style.NONE);
                box.propX().setValue(col * (width + gap)); box.propY().setValue(row * (height + gap));
                box.propWidth().setValue(width); box.propHeight().setValue(height);
                box.propTransparent().setValue(w().propTransparent().getValue());
                for (final Widget c : ModelReader.parseXML(xml.toString(java.nio.charset.StandardCharsets.UTF_8)).getChildren()) box.runtimeChildren().addChild(c);
                box.propMacros().setValue(instance.macros().getValue());
                all.runtimeChildren().addChild(box);
                right = Math.max(right, col * (width + gap) + width); bottom = Math.max(bottom, row * (height + gap) + height);
            }
            all.propWidth().setValue(Math.max(right, 1)); all.propHeight().setValue(Math.max(bottom, 1));
            all.expandMacros(w().getEffectiveMacros());
            return all;
        }
    }
}
