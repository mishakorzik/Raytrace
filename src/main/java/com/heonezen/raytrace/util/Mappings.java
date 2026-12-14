package com.heonezen.raytrace.util;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

// Translates Mojang names of game classes and members to the names the running game uses.
// 1.20.6 and newer runs on Mojang's own names, so this does nothing there. Forge 1.18 - 1.20.4 (and NeoForge 1.20.1) runs on SRG
// member names; the translation for exactly those versions ships in this jar (raytrace/names-srg.gz, built by tools/SrgTable.java)
// and is read once.
public final class Mappings {

    private static final ClassLoader LOADER = Mappings.class.getClassLoader();
    private static final String TABLE_RESOURCE = "raytrace/names-srg.gz";
    private static final String AMBIGUOUS = "\u0000";

    // The names of one game version, read from the table.
    static final class Table {
        // Mojang class name -> runtime class name, and back (dotted names).
        final Map<String, String> classes = new HashMap<>();
        final Map<String, String> classesBack = new HashMap<>();
        // "mojangOwner#field" -> runtime field name.
        final Map<String, String> fields = new HashMap<>();
        // "mojangOwner#method(params)" and "mojangOwner#method/paramCount" -> runtime method name.
        final Map<String, String> methods = new HashMap<>();
        // Whether the version was listed (otherwise the newest names were taken).
        boolean known;

        private record Entry(char kind, String owner, String name, String params, String runtime, int rank) {}

        // Reads the table for one game version. Each entry carries the versions it holds for as a bit mask (none written: all of
        // them). A version the table does not list (a snapshot) takes, for every name, the newest entry. Null for a broken table.
        static Table parse(BufferedReader reader, String version) throws java.io.IOException {
            String header = reader.readLine();
            if (header == null || !header.startsWith("raytrace-names 1 ")) {
                return null;
            }
            String[] versions = header.substring("raytrace-names 1 ".length()).split(" ");
            int bit = -1;
            for (int i = 0; i < versions.length; i++) {
                if (versions[i].equals(version)) {
                    bit = i;
                    break;
                }
            }
            Table table = new Table();
            table.known = bit >= 0;
            int all = (1 << versions.length) - 1;
            Map<String, Entry> chosen = new java.util.LinkedHashMap<>();
            String owner = null;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                char kind = line.charAt(0);
                if (kind == 'C') {
                    owner = line.substring(2);
                    continue;
                }
                if (owner == null) {
                    continue;
                }
                String[] parts = line.split(" ");
                int maskIndex;
                Entry entry;
                switch (kind) {
                    case '=' -> {
                        maskIndex = 2;
                        entry = new Entry(kind, owner, null, null, parts[1], 0);
                    }
                    case 'f' -> {
                        maskIndex = 3;
                        entry = new Entry(kind, owner, parts[1], null, parts[2], 0);
                    }
                    case 'm' -> {
                        maskIndex = 4;
                        entry = new Entry(kind, owner, parts[1], parts[2], parts[3], 0);
                    }
                    default -> {
                        continue;
                    }
                }
                int mask = parts.length > maskIndex ? (int) Long.parseLong(parts[maskIndex], 16) : all;
                String key = kind + owner + "#" + entry.name() + entry.params();
                if (table.known) {
                    if ((mask & (1 << bit)) != 0) {
                        chosen.put(key, entry);
                    }
                    continue;
                }
                int rank = 31 - Integer.numberOfLeadingZeros(mask);
                Entry previous = chosen.get(key);
                if (previous == null || previous.rank() < rank) {
                    chosen.put(key, new Entry(entry.kind(), entry.owner(), entry.name(), entry.params(), entry.runtime(), rank));
                }
            }
            Set<String> seenByCount = new HashSet<>();
            for (Entry entry : chosen.values()) {
                switch (entry.kind()) {
                    case '=' -> {
                        table.classes.put(entry.owner(), entry.runtime());
                        table.classesBack.put(entry.runtime(), entry.owner());
                    }
                    case 'f' -> table.fields.put(entry.owner() + "#" + entry.name(), entry.runtime());
                    default -> {
                        table.methods.put(entry.owner() + "#" + entry.name() + entry.params(), entry.runtime());
                        String byCount = entry.owner() + "#" + entry.name() + "/" + parameterCount(entry.params());
                        if (seenByCount.add(byCount)) {
                            table.methods.put(byCount, entry.runtime());
                        } else if (!entry.runtime().equals(table.methods.get(byCount))) {
                            table.methods.put(byCount, AMBIGUOUS);
                        }
                    }
                }
            }
            // A table with no class renames is still a table: on SRG only members are translated.
            return table.classes.isEmpty() && table.methods.isEmpty() && table.fields.isEmpty() ? null : table;
        }

        // The runtime name of a method on this class or anything it extends, given the Mojang names of its hierarchy.
        String method(List<String> hierarchy, String exact, String byCount) {
            for (String name : hierarchy) {
                String runtime = methods.get(name + exact);
                if (runtime != null) {
                    return runtime;
                }
            }
            for (String name : hierarchy) {
                String runtime = methods.get(name + byCount);
                if (runtime != null && !runtime.equals(AMBIGUOUS)) {
                    return runtime;
                }
            }
            return null;
        }
    }

    // Why the table was not used, for the start-up log (null when it is, or when it is not needed).
    private static String problem;
    private static String gameVersion = "unknown";
    // The names of the running version, or null when the game runs under Mojang's names (or the table cannot be read).
    private static final Table TABLE = load();
    private static final boolean ACTIVE = TABLE != null;
    private static final Map<String, String> CLASSES = ACTIVE ? TABLE.classes : Map.of();
    private static final Map<String, String> CLASSES_BACK = ACTIVE ? TABLE.classesBack : Map.of();
    private static final Map<String, String> FIELDS = ACTIVE ? TABLE.fields : Map.of();

    private Mappings() {}

    private static Table load() {
        gameVersion = detectGameVersion();
        if (hasMojangMembers()) {
            // The game runs on Mojang's names (1.20.6+): nothing to translate.
            return null;
        }
        try (InputStream raw = resource()) {
            if (raw == null) {
                problem = "the name table " + TABLE_RESOURCE + " is missing from the jar";
                return null;
            }
            Table table = read(raw, gameVersion);
            if (table == null) {
                problem = "the name table could not be read";
            } else if (!table.known) {
                problem = "Minecraft " + gameVersion + " is not in the name table; the names of the newest listed version are used";
            }
            return table;
        } catch (Exception exception) {
            problem = "the name table could not be read: " + exception;
            return null;
        }
    }

    // Reads a gzipped table for one version (tests read the bundled one for every version this way).
    static Table read(InputStream gzipped, String version) throws java.io.IOException {
        return Table.parse(new BufferedReader(new InputStreamReader(new GZIPInputStream(gzipped), StandardCharsets.UTF_8)), version);
    }
    private static String detectGameVersion() {
        String forced = System.getProperty("raytrace.gameVersion");
        if (forced != null && !forced.isBlank()) {
            return forced.trim();
        }
        String version = loaderVersion();
        return version != null ? version : "unknown";
    }

    // The Minecraft version the loader reports: FMLLoader.versionInfo() up to 21.x, FMLLoader.getCurrent().getVersionInfo() since.
    private static String loaderVersion() {
        for (String className : new String[]{"net.minecraftforge.fml.loading.FMLLoader", "net.neoforged.fml.loading.FMLLoader"}) {
            try {
                Class<?> loader = Class.forName(className, false, LOADER);
                Object info;
                try {
                    info = loader.getMethod("versionInfo").invoke(null);
                } catch (NoSuchMethodException newer) {
                    Object current = loader.getMethod("getCurrent").invoke(null);
                    info = current.getClass().getMethod("getVersionInfo").invoke(current);
                }
                Object version = info.getClass().getMethod("mcVersion").invoke(info);
                if (version != null) {
                    return version.toString();
                }
            } catch (Throwable missing) {
                // the other loader
            }
        }
        return null;
    }

    // Whether the game's members are named the Mojang way: Entity.getId exists on 1.20.6 and newer, and is m_19879_ before that.
    private static boolean hasMojangMembers() {
        try {
            Class.forName("net.minecraft.world.entity.Entity", false, LOADER).getMethod("getId");
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException missing) {
            return false;
        }
    }

    private static InputStream resource() {
        for (ClassLoader loader : new ClassLoader[]{LOADER, Thread.currentThread().getContextClassLoader()}) {
            if (loader != null) {
                InputStream stream = loader.getResourceAsStream(TABLE_RESOURCE);
                if (stream != null) {
                    return stream;
                }
            }
        }
        return null;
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

    // Whether names are translated (the game runs under intermediary names).
    public static boolean active() {
        return ACTIVE;
    }

    // Why the translation is not in use although the game needs it, or a note about it; null when all is well.
    public static String problem() {
        return problem;
    }

    // The game version the table was read for.
    public static String gameVersion() {
        return gameVersion;
    }

    // The runtime name of a class given by its Mojang name.
    public static String className(String mojangName) {
        return ACTIVE ? CLASSES.getOrDefault(mojangName, mojangName) : mojangName;
    }

    // The Mojang name of a runtime class (its own name when it is not a game class).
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
        // The exact signature anywhere in the hierarchy wins over a same-count overload of a subclass.
        String runtime = TABLE.method(hierarchy(owner), "#" + mojangName + params.append(')'), "#" + mojangName + "/" + parameters.length);
        // Not translated: a name the game keeps as it is (equals, toString, values, a library interface's method).
        return runtime != null ? runtime : mojangName;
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

    // A class by its Mojang name, or null when this version has none (never initialised here).
    public static Class<?> optionalClass(String mojangName) {
        try {
            return Class.forName(className(mojangName), false, LOADER);
        } catch (ClassNotFoundException | LinkageError exception) {
            return null;
        }
    }

    public static Method method(Class<?> owner, String mojangName, Class<?>... parameters) throws NoSuchMethodException {
        return owner.getMethod(methodName(owner, mojangName, parameters), parameters);
    }

    public static Method declaredMethod(Class<?> owner, String mojangName, Class<?>... parameters) throws NoSuchMethodException {
        return owner.getDeclaredMethod(methodName(owner, mojangName, parameters), parameters);
    }

    // A method of this class or any superclass, public or not (made accessible).
    public static Method anyMethod(Class<?> owner, String mojangName, Class<?>... parameters) throws NoSuchMethodException {
        String runtime = methodName(owner, mojangName, parameters);
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            try {
                Method found = current.getDeclaredMethod(runtime, parameters);
                found.setAccessible(true);
                return found;
            } catch (NoSuchMethodException ignored) {
                // keep walking up
            }
        }
        Method found = owner.getMethod(runtime, parameters);
        found.setAccessible(true);
        return found;
    }

    // A public field of this class or a superclass. The name is looked up on the class that declares it.
    public static Field field(Class<?> owner, String mojangName) throws NoSuchFieldException {
        if (!ACTIVE) {
            return owner.getField(mojangName);
        }
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            String runtime = FIELDS.get(mojangName(current) + "#" + mojangName);
            if (runtime != null) {
                try {
                    Field found = current.getDeclaredField(runtime);
                    if (Modifier.isPublic(found.getModifiers())) {
                        return found;
                    }
                } catch (NoSuchFieldException ignored) {
                    // keep walking up
                }
            }
        }
        return owner.getField(mojangName);
    }

    // A field declared by exactly this class, under this class's own mapping only.
    public static Field declaredField(Class<?> owner, String mojangName) throws NoSuchFieldException {
        if (!ACTIVE) {
            return owner.getDeclaredField(mojangName);
        }
        String runtime = FIELDS.get(mojangName(owner) + "#" + mojangName);
        return owner.getDeclaredField(runtime != null ? runtime : mojangName);
    }

    // A field of this class or any superclass, public or not (made accessible).
    public static Field anyField(Class<?> owner, String mojangName) throws NoSuchFieldException {
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            try {
                Field found = declaredField(current, mojangName);
                found.setAccessible(true);
                return found;
            } catch (NoSuchFieldException ignored) {
                // keep walking up
            }
        }
        throw new NoSuchFieldException(mojangName + " on " + owner.getName());
    }
}
