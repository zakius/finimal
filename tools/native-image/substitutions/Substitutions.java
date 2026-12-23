import androidx.compose.material3.internal.Strings;
import androidx.compose.material3.internal.Translations;
import androidx.compose.material3.l10n.EnKt;
import androidx.compose.material3.l10n.PlKt;
import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.prefs.Preferences;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import javax.swing.JComponent;
import javax.swing.text.View;
import kotlinx.serialization.descriptors.SerialDescriptor;
import kotlinx.serialization.encoding.Decoder;
import kotlinx.serialization.json.Json;
import kotlinx.serialization.json.internal.JsonNamesMapKt;

/**
 * Methods the native image leaves out, because each brings in a lot of code for something the app doesn't use, and at the
 * end, faster ones for reading a library.
 */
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

// AWT reads and writes the pictures on the clipboard with it, in five formats. The app copies and pastes only text.
@TargetClass(className = "javax.imageio.ImageIO")
@Substitute
final class Target_javax_imageio_ImageIO {
    @Substitute
    public static String[] getWriterMIMETypes() { return new String[0]; }

    @Substitute
    public static Iterator<ImageReader> getImageReadersByMIMEType(String type) { return Collections.emptyIterator(); }

    @Substitute
    public static Iterator<ImageWriter> getImageWritersByMIMEType(String type) { return Collections.emptyIterator(); }

    @Substitute
    public static ImageInputStream createImageInputStream(Object input) { return null; }

    @Substitute
    public static ImageOutputStream createImageOutputStream(Object output) { return null; }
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

// A saved library is read at start, with thousands of the values below. As the libraries read them, they made half of the
// objects that takes: a regular expression for each id, optional parts tried for each date, and for each enum the
// position in the file, which only an error message shows.

@TargetClass(className = "org.jellyfin.sdk.model.serializer.UUIDSerializerKt")
final class Target_org_jellyfin_sdk_model_serializer_UUIDSerializerKt {
    @Substitute
    public static UUID toUUID(String id) {
        if (id.length() != 32) return UUID.fromString(id);
        return new UUID(Long.parseUnsignedLong(id, 0, 16, 16), Long.parseUnsignedLong(id, 16, 32, 16));
    }
}

@TargetClass(className = "org.jellyfin.sdk.model.serializer.DateTimeSerializer")
final class Target_org_jellyfin_sdk_model_serializer_DateTimeSerializer {
    @Substitute
    public LocalDateTime deserialize(Decoder decoder) {
        String date = decoder.decodeString();
        try {
            ZonedDateTime parsed = date.endsWith("Z")
                ? LocalDateTime.parse(date.substring(0, date.length() - 1)).atZone(ZoneOffset.UTC)
                : ZonedDateTime.parse(date);
            return parsed.withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        } catch (DateTimeParseException e) {
            return LocalDateTime.MIN; // The server sends 0001-01-01T00:00:00 for some missing dates.
        }
    }
}

@TargetClass(className = "kotlinx.serialization.json.internal.StreamingJsonDecoder")
final class Target_kotlinx_serialization_json_internal_StreamingJsonDecoder {
    @Alias
    private Json json;

    @Alias
    public native String decodeString();

    @Substitute
    public int decodeEnum(SerialDescriptor type) {
        return JsonNamesMapKt.getJsonNameIndexOrThrow(type, json, decodeString(), "");
    }
}
