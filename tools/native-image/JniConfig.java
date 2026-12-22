import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Prints native-image metadata for everything the given native libraries can look up through JNI. The tracing agent
 * records only the lookups that happen on Xvfb: it misses, for example, AWT's handler for X errors and Skia's OpenGL
 * path. A lookup the image lacks throws NoSuchMethodError on the user's screen.
 *
 * A library names a class in two ways: as a string for FindClass (java/awt/Insets), or in the name of an exported
 * native method (Java_sun_awt_X11_XToolkit_initIDs), which gets its class as an argument. The second kind counts only
 * for JDK classes: Skia's natives never look anything up on that argument. It names members as strings too, so of each
 * class and its superclasses only the members whose names are in the libraries are listed.
 *
 * Usage: java -cp <app classpath> JniConfig.java <library>...
 */
class JniConfig {
    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z0-9_$/]{6,}");

    public static void main(String[] paths) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (String path : paths) bytes.write(Files.readAllBytes(Path.of(path)));
        String libraries = bytes.toString(StandardCharsets.ISO_8859_1);

        Set<Class<?>> types = new TreeSet<>(Comparator.comparing(Class::getName));
        Matcher m = CLASS_NAME.matcher(libraries);
        while (m.find()) {
            String name = m.group();
            if (name.startsWith("Java_")) add(exportedClass(name), true, types);
            else if (name.indexOf('/') > 0) add(name.replace('/', '.'), false, types);
        }

        List<String> entries = new ArrayList<>();
        for (Class<?> type : types) {
            List<String> fields = new ArrayList<>();
            for (Field f : type.getDeclaredFields()) {
                if (names(libraries, f.getName())) fields.add("{\"name\": \"" + f.getName() + "\"}");
            }
            List<String> methods = new ArrayList<>();
            for (Method method : type.getDeclaredMethods()) {
                if (names(libraries, method.getName())) methods.add(member(method.getName(), method));
            }
            for (Constructor<?> constructor : type.getDeclaredConstructors()) methods.add(member("<init>", constructor));
            entries.add("{\"type\": \"" + type.getName() + "\", \"jniAccessible\": true, \"fields\": " + fields + ", \"methods\": " + methods + "}");
        }
        System.err.println("JniConfig: " + types.size() + " classes");
        System.out.println("{\"reflection\": [\n" + String.join(",\n", entries) + "\n]}");
    }

    /** C strings end in a zero byte. What comes before is left open, as linkers store "Handler" inside "ErrorHandler". */
    private static boolean names(String libraries, String member) {
        return libraries.contains(member + "\0");
    }

    private static String member(String name, Executable e) {
        List<String> parameters = new ArrayList<>();
        for (Class<?> p : e.getParameterTypes()) parameters.add("\"" + p.getTypeName() + "\"");
        return "{\"name\": \"" + name + "\", \"parameterTypes\": " + parameters + "}";
    }

    /** Java_sun_awt_X11_XToolkit_initIDs is sun.awt.X11.XToolkit; in JNI names _1 stands for an underscore. */
    private static String exportedClass(String export) {
        String name = export.substring("Java_".length()).replace("_1", "\0").replaceFirst("__.*", "").replace('_', '.');
        return name.substring(0, Math.max(0, name.lastIndexOf('.'))).replace('\0', '_');
    }

    private static void add(String name, boolean jdkOnly, Set<Class<?>> types) {
        Class<?> type;
        try {
            type = Class.forName(name, false, JniConfig.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return;
        }
        if (jdkOnly && !type.getModule().isNamed()) return;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) types.add(c);
    }
}
