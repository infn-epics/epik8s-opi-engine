package epik8s.engine;

import java.util.Map;
import org.csstudio.display.actions.*;
import org.csstudio.display.builder.model.*;
import org.csstudio.display.builder.model.spi.*;
import org.csstudio.display.builder.model.util.ModelResourceUtil;
import org.csstudio.display.builder.representation.ToolkitRepresentation;
import org.phoebus.framework.macros.*;

/** Actions that on the desktop open a window or start a program: the browser opens displays and pages, programs are refused. */
public final class Handlers {
    private Handlers() { }

    private static Session session(final Widget w) throws Exception { return ((HeadlessToolkit) (Object) ToolkitRepresentation.getToolkit(w.getTopDisplayModel())).session; }

    public static class OpenDisplay implements ActionHandler {
        @Override public boolean matches(final ActionInfo a) { return a.getType().equalsIgnoreCase(OpenDisplayAction.OPEN_DISPLAY); }
        @Override public void handleAction(final Widget w, final ActionInfo info) {
            try {
                final OpenDisplayAction a = (OpenDisplayAction) info;
                final Macros macros = new Macros(a.getMacros());
                macros.expandValues(w.getEffectiveMacros());
                // As the desktop version: the action's macros first, then the widget's properties; relative to the display of the widget.
                final String file = MacroHandler.replace(w.getMacrosOrProperties(), MacroHandler.replace(new MacroOrSystemProvider(macros), a.getFile()));
                session(w).open(ModelResourceUtil.resolveResource((String) w.getDisplayModel().getUserData(DisplayModel.USER_DATA_INPUT_FILE), file), a.getTarget().name().toLowerCase(), macros, a.getDescription());
            } catch (final Exception ex) { Session.problem("Cannot open a display from " + w.getName() + ": " + ex.getMessage()); }
        }
    }

    public static class OpenPage implements ActionHandler {
        @Override public boolean matches(final ActionInfo a) { return a.getType().equalsIgnoreCase(OpenWebPageAction.OPEN_WEBPAGE); }
        @Override public void handleAction(final Widget w, final ActionInfo info) {
            try { session(w).send("web", "url", MacroHandler.replace(w.getMacrosOrProperties(), ((OpenWebPageAction) info).getURL())); } catch (final Exception ex) { Session.problem(ex.getMessage()); }
        }
    }

    public static class Refused implements ActionHandler {
        private static final Map<String, String> WHY = Map.of(ExecuteCommandAction.EXECUTE_COMMAND, "starts a program", OpenFileAction.OPEN_FILE, "opens a file on the control room computer");
        @Override public boolean matches(final ActionInfo a) { return WHY.containsKey(a.getType().toLowerCase()); }
        @Override public void handleAction(final Widget w, final ActionInfo a) {
            try { session(w).send("toast", "text", "“" + a.getDescription() + "” " + WHY.get(a.getType().toLowerCase()) + ": use Phoebus for it"); } catch (final Exception ex) { Session.problem(ex.getMessage()); }
        }
    }
}
