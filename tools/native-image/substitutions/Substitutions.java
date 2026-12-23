import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import java.util.prefs.Preferences;
import javax.swing.JComponent;
import javax.swing.text.View;

/** JDK methods the native image leaves out, because each brings in a lot of code for something the app doesn't use. */
final class Substitutions {}

// Java's menu for switching between its own input methods keeps the choice in java.util.prefs, which needs the JDK's XML
// parser. Here typing goes through the system's input method (XIM), so there is no such menu.

@TargetClass(className = "sun.awt.im.InputContext")
final class Target_sun_awt_im_InputContext {
    @Substitute
    private void initializeInputMethodSelectionKey() {}
}

@TargetClass(className = "sun.awt.im.ExecutableInputMethodManager")
final class Target_sun_awt_im_ExecutableInputMethodManager {
    /** Null is what the callers get when there are no saved choices. */
    @Substitute
    private Preferences getUserRoot() { return null; }
}

// Swing shows a label whose text starts with <html> through its HTML editor. No label here does.
@TargetClass(className = "javax.swing.plaf.basic.BasicHTML")
final class Target_javax_swing_plaf_basic_BasicHTML {
    @Substitute
    public static boolean isHTMLString(String s) { return false; }

    @Substitute
    public static View createHTMLView(JComponent c, String html) { throw new UnsupportedOperationException(); }
}
