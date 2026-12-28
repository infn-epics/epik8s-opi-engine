package epik8s.engine;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.csstudio.display.builder.model.*;
import org.csstudio.display.builder.representation.ToolkitRepresentation;

/** The drawing layer of Phoebus, without drawing: changes and dialogs are passed to a {@link Session}. */
public class HeadlessToolkit extends ToolkitRepresentation<Object, Object> {
    static final Object PARENT = new Object();
    private final ExecutorService ui = Executors.newSingleThreadExecutor(r -> { final Thread t = new Thread(r, "HeadlessUI"); t.setDaemon(true); return t; });
    final Session session;

    HeadlessToolkit(final Session session) { super(false); this.session = session; }

    @Override public void execute(final Runnable command) { if (!ui.isShutdown()) ui.execute(command); }

    void stop() { ui.shutdown(); shutdown(); }

    /** Displays are opened by {@link Handlers.OpenDisplay}, so this is not reached. */
    @Override public ToolkitRepresentation<Object, Object> openNewWindow(final DisplayModel model, final Consumer<DisplayModel> close) { return this; }

    @Override public void closeWindow(final DisplayModel model) { session.send("close"); }

    @Override public void showMessageDialog(final Widget w, final String message) { session.ask("message", message, null, null); }
    @Override public void showErrorDialog(final Widget w, final String error) { session.ask("error", error, null, null); }
    @Override public boolean showConfirmationDialog(final Widget w, final String question) { return "true".equals(session.ask("confirm", question, null, null)); }
    @Override public String showSelectionDialog(final Widget w, final String title, final List<String> options) { return session.ask("select", title, options, null); }
    @Override public String showPasswordDialog(final Widget w, final String title, final String correct) {
        // The expected password stays on this side.
        final String given = session.ask("password", title, null, null);
        return given != null && (correct == null || correct.equals(given)) ? given : null;
    }
    @Override public String showSaveAsDialog(final Widget w, final String initial) { return session.ask("save", "Save as", null, initial); }

    @Override public Future<Boolean> playAudio(final String url) { return CompletableFuture.completedFuture(false); }
    @Override public void openFile(final String path) { session.send("toast", "text", "Opening files needs Phoebus: " + path); }
    @Override public void openWebBrowser(final String url) { session.send("web", "url", url); }
}
