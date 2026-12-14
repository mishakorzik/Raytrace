package com.heonezen.raytrace.util;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

// Translates Mojang names of server classes and members to the names the running server uses.
// Paper 1.20.5+ runs on Mojang names, so this does nothing there. Paper 1.18 - 1.20.4 runs on Spigot names and ships the
// translation table in its own jar (META-INF/mappings/reobf.tiny), which is read once here.
public final class Mappings {

    private static final ClassLoader LOADER = Mappings.class.getClassLoader();
    private static final String AMBIGUOUS = "\u0000";

    // Mojang class name -> runtime class name, and back (dotted names).
    private static final Map<String, String> CLASSES = new HashMap<>();
    private static final Map<String, String> CLASSES_BACK = new HashMap<>();
    // "mojangOwner#field" -> runtime field name.
    private static final Map<String, String> FIELDS = new HashMap<>();
    // "mojangOwner#method(params)" and "mojangOwner#method/paramCount" -> runtime method name.
    private static final Map<String, String> METHODS = new HashMap<>();
    private static final boolean ACTIVE = load();

    private Mappings() {}

    private static boolean load() {
        if (exists("net.minecraft.server.level.ServerLevel")) {
            return false;
        }
        InputStream stream = resource();
        if (stream == null) {
            return false;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            if (header == null || !header.startsWith("tiny\t2\t")) {
                return false;
            }
            String owner = null;
            Set<String> seenByCount = new HashSet<>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("c\t")) {
                    String[] parts = line.split("\t", -1);
                    owner = dotted(parts[1]);
                    String runtime = parts.length > 2 && !parts[2].isEmpty() ? dotted(parts[2]) : owner;
                    CLASSES.put(owner, runtime);
                    CLASSES_BACK.put(runtime, owner);
                } else if (owner != null && (line.startsWith("\tf\t") || line.startsWith("\tm\t"))) {
                    String[] parts = line.substring(1).split("\t", -1);
                    if (parts.length < 4 || parts[3].isEmpty()) {
                        continue;
                    }
                    String descriptor = parts[1];
                    String name = parts[2];
                    String runtime = parts[3];
                    if (parts[0].equals("f")) {
                        FIELDS.put(owner + "#" + name, runtime);
                    } else {
                        String params = descriptor.substring(0, descriptor.indexOf(')') + 1);
                        METHODS.put(owner + "#" + name + params, runtime);
                        String byCount = owner + "#" + name + "/" + parameterCount(params);
                        if (seenByCount.add(byCount)) {
                            METHODS.put(byCount, runtime);
                        } else if (!runtime.equals(METHODS.get(byCount))) {
                            METHODS.put(byCount, AMBIGUOUS);
                        }
                    }
                }
            }
            return !CLASSES.isEmpty();
        } catch (Exception exception) {
            return false;
        }
    }

    private static InputStream resource() {
        String path = "META-INF/mappings/reobf.tiny";
        for (ClassLoader loader : new ClassLoader[]{LOADER, Thread.currentThread().getContextClassLoader(), ClassLoader.getSystemClassLoader()}) {
            if (loader != null) {
                InputStream stream = loader.getResourceAsStream(path);
                if (stream != null) {
                    return stream;
                }
            }
        }
        return null;
    }

    private static boolean exists(String name) {
        try {
            Class.forName(name, false, LOADER);
            return true;
        } catch (ClassNotFoundException | LinkageError exception) {
            return false;
        }
    }

    private static String dotted(String name) {
        return name.replace('/', '.');
    }

    private static int parameterCount(String params) {
        int count = 0;
        for (int i = 1; i < params.length() - 1; i++) {
            char c = params.charAt(i);
            if (c == '[') {
                continue;
            }
            count++;
            if (c == 'L') {
                i = params.indexOf(';', i);
            }
        }
        return count;
    }

    // The runtime name of a class given by its Mojang name.
    public static String className(String mojangName) {
        return ACTIVE ? CLASSES.getOrDefault(mojangName, mojangName) : mojangName;
    }

    // The Mojang name of a runtime class (its own name when it is not a server class).
    public static String mojangName(Class<?> type) {
        return ACTIVE ? CLASSES_BACK.getOrDefault(type.getName(), type.getName()) : type.getName();
    }

    // Like Class#getSimpleName, but by the Mojang name, so packet and entity classes are recognised on every version.
    public static String simpleName(Class<?> type) {
        if (!ACTIVE) {
            return type.getSimpleName();
        }
        String name = mojangName(type);
        return name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1);
    }

    // The runtime name of a method on this class, its superclasses or interfaces.
    public static String methodName(Class<?> owner, String mojangName, Class<?>... parameters) {
        if (!ACTIVE) {
            return mojangName;
        }
        StringBuilder params = new StringBuilder("(");
        for (Class<?> parameter : parameters) {
            params.append(descriptor(parameter));
        }
        List<String> hierarchy = hierarchy(owner);
        // The exact signature anywhere in the hierarchy wins over a same-count overload of a subclass.
        String exact = "#" + mojangName + params.append(')');
        for (String name : hierarchy) {
            String runtime = METHODS.get(name + exact);
            if (runtime != null) {
                return runtime;
            }
        }
        String byCount = "#" + mojangName + "/" + parameters.length;
        for (String name : hierarchy) {
            String runtime = METHODS.get(name + byCount);
            if (runtime != null && !runtime.equals(AMBIGUOUS)) {
                return runtime;
            }
        }
        return unmapped(owner, mojangName);
    }

    // The Mojang names of a class, its superclasses and interfaces, nearest first.
    private static List<String> hierarchy(Class<?> owner) {
        List<String> names = new ArrayList<>();
        ArrayDeque<Class<?>> queue = new ArrayDeque<>();
        Set<Class<?>> seen = new HashSet<>();
        queue.add(owner);
        while (!queue.isEmpty()) {
            Class<?> current = queue.poll();
            if (!seen.add(current)) {
                continue;
            }
            names.add(mojangName(current));
            if (current.getSuperclass() != null) {
                queue.add(current.getSuperclass());
            }
            Collections.addAll(queue, current.getInterfaces());
        }
        return names;
    }

    // A name with no mapping is used as it is (Paper's own members, names Spigot kept), except a one-letter name on a
    // server class: there it can only be the obfuscated name of some other member (an "x" asked for may be Spigot's "x"), so it must not match.
    private static String unmapped(Class<?> owner, String mojangName) {
        return mojangName.length() == 1 && CLASSES_BACK.containsKey(owner.getName()) ? AMBIGUOUS + mojangName : mojangName;
    }

    private static String descriptor(Class<?> type) {
        if (type.isArray()) {
            return "[" + descriptor(type.getComponentType());
        }
        if (type.isPrimitive()) {
            if (type == int.class) return "I";
            if (type == long.class) return "J";
            if (type == boolean.class) return "Z";
            if (type == double.class) return "D";
            if (type == float.class) return "F";
            if (type == byte.class) return "B";
            if (type == short.class) return "S";
            if (type == char.class) return "C";
            return "V";
        }
        return "L" + mojangName(type).replace('.', '/') + ";";
    }

    // ---- drop-in replacements for the reflection calls ----

    public static Class<?> forName(String mojangName) throws ClassNotFoundException {
        return Class.forName(className(mojangName), true, LOADER);
    }

    public static Class<?> forName(String mojangName, boolean initialize, ClassLoader loader) throws ClassNotFoundException {
        return Class.forName(className(mojangName), initialize, loader);
    }

    public static Method method(Class<?> owner, String mojangName, Class<?>... parameters) throws NoSuchMethodException {
        return owner.getMethod(methodName(owner, mojangName, parameters), parameters);
    }

    public static Method declaredMethod(Class<?> owner, String mojangName, Class<?>... parameters) throws NoSuchMethodException {
        return owner.getDeclaredMethod(methodName(owner, mojangName, parameters), parameters);
    }

    // A public field of this class or a superclass. The name is looked up on the class that declares it: an obfuscated
    // name is only unique within one class, and a subclass often has a field of its own under the same short name.
    public static Field field(Class<?> owner, String mojangName) throws NoSuchFieldException {
        if (!ACTIVE) {
            return owner.getField(mojangName);
        }
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            String runtime = FIELDS.get(mojangName(current) + "#" + mojangName);
            if (runtime != null) {
                try {
                    Field found = current.getDeclaredField(runtime);
                    if (java.lang.reflect.Modifier.isPublic(found.getModifiers())) {
                        return found;
                    }
                } catch (NoSuchFieldException ignored) {
                    // keep walking up, as the mods' Mappings.field does
                }
            }
        }
        return owner.getField(unmapped(owner, mojangName));
    }

    // A field declared by exactly this class, under this class's own mapping only.
    public static Field declaredField(Class<?> owner, String mojangName) throws NoSuchFieldException {
        if (!ACTIVE) {
            return owner.getDeclaredField(mojangName);
        }
        String runtime = FIELDS.get(mojangName(owner) + "#" + mojangName);
        return owner.getDeclaredField(runtime != null ? runtime : unmapped(owner, mojangName));
    }
}
