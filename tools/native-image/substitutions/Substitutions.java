import androidx.compose.material3.internal.Strings;
import androidx.compose.material3.internal.Translations;
import androidx.compose.material3.l10n.EnKt;
import androidx.compose.material3.l10n.PlKt;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import java.util.Map;
import java.util.prefs.Preferences;
import javax.swing.JComponent;
import javax.swing.text.View;

/** Methods the native image leaves out, because each brings in a lot of code for something the app doesn't use. */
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

// AWT looks up Java's remote method calls when anything is copied, by names the image doesn't have, and copying failed on
// that. Nothing here uses them.
@TargetClass(className = "sun.datatransfer.DataFlavorUtil", innerClass = "RMI")
@Substitute
final class Target_sun_datatransfer_DataFlavorUtil_RMI {
    @Substitute
    static Class<?> remoteClass() { return null; }

    @Substitute
    public static boolean isRemote(Class<?> c) { return false; }

    @Substitute
    public static Object newMarshalledObject(Object obj) { throw new UnsupportedOperationException(); }

    @Substitute
    public static Object getMarshalledObject(Object obj) { throw new UnsupportedOperationException(); }
}

// Material's own strings, mostly names of its components for screen readers. Each of its 90 languages is 58 KB of code. The
// image has the locales English and Polish. Null means the language is missing, and Material then asks for "", English.
@TargetClass(className = "androidx.compose.material3.l10n.TranslationsKt")
final class Target_androidx_compose_material3_l10n_TranslationsKt {
    @Substitute
    public static Map<Strings, String> translationFor(String localeTag) {
        return switch (localeTag) {
            case "" -> EnKt.en(Translations.INSTANCE);
            case "pl" -> PlKt.pl(Translations.INSTANCE);
            default -> null;
        };
    }
}
