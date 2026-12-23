import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import java.util.prefs.Preferences;

/**
 * JDK methods the native image leaves out. Java's menu for switching between its own input methods keeps the choice in
 * java.util.prefs, which brings the JDK's XML parser with it, 3.5 MB of code. Here typing goes through the system's
 * input method (XIM), so there is no such menu.
 */
final class Substitutions {}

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
