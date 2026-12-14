package com.heonezen.raytrace.util;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

// The game's classes and members, named the way Mojang names them - which is what NeoForge runs on for every supported version
// (1.20.2 and newer). Nothing is translated here: this class is the one place the engine goes through to reach a game member, so
// the naming lives in a single seam instead of being spread over the reflection calls.
public final class Mappings {

    private static final ClassLoader LOADER = Mappings.class.getClassLoader();

    private Mappings() {}

    // Whether names have to be translated for this game version. NeoForge never needs it: 1.20.2 and newer run on Mojang's names.
    public static boolean active() {
        return false;
    }

    // Why the names cannot be used as they are, or null. Nothing to report here.
    public static String problem() {
        return null;
    }

    // The Minecraft version the loader reports: FMLLoader.versionInfo() up to 21.x, FMLLoader.getCurrent().getVersionInfo() since.
    public static String gameVersion() {
        String forced = System.getProperty("raytrace.gameVersion");
        if (forced != null && !forced.isBlank()) {
            return forced.trim();
        }
        String version = loaderVersion();
        return version != null ? version : "unknown";
    }

    private static String loaderVersion() {
        for (String className : new String[]{"net.neoforged.fml.loading.FMLLoader", "net.minecraftforge.fml.loading.FMLLoader"}) {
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

    // Like Class#getSimpleName, for a class the game may have loaded through another loader.
    public static String simpleName(Class<?> type) {
        return type.getSimpleName();
    }

    // ---- the reflection calls the engine uses ----

    public static Class<?> forName(String name) throws ClassNotFoundException {
        return Class.forName(name, true, LOADER);
    }

    public static Class<?> forName(String name, boolean initialize, ClassLoader loader) throws ClassNotFoundException {
        return Class.forName(name, initialize, loader);
    }

    // A class by name, or null when this version has none (never initialised here).
    public static Class<?> optionalClass(String name) {
        try {
            return Class.forName(name, false, LOADER);
        } catch (ClassNotFoundException | LinkageError exception) {
            return null;
        }
    }

    public static Method method(Class<?> owner, String name, Class<?>... parameters) throws NoSuchMethodException {
        return owner.getMethod(name, parameters);
    }

    public static Method declaredMethod(Class<?> owner, String name, Class<?>... parameters) throws NoSuchMethodException {
        return owner.getDeclaredMethod(name, parameters);
    }

    // A method of this class or any superclass, public or not (made accessible).
    public static Method anyMethod(Class<?> owner, String name, Class<?>... parameters) throws NoSuchMethodException {
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            try {
                Method found = current.getDeclaredMethod(name, parameters);
                found.setAccessible(true);
                return found;
            } catch (NoSuchMethodException ignored) {
                // keep walking up
            }
        }
        Method found = owner.getMethod(name, parameters);
        found.setAccessible(true);
        return found;
    }

    // A public field of this class or a superclass.
    public static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        return owner.getField(name);
    }

    // A field declared by exactly this class.
    public static Field declaredField(Class<?> owner, String name) throws NoSuchFieldException {
        return owner.getDeclaredField(name);
    }

    // A field of this class or any superclass, public or not (made accessible).
    public static Field anyField(Class<?> owner, String name) throws NoSuchFieldException {
        for (Class<?> current = owner; current != null; current = current.getSuperclass()) {
            try {
                Field found = current.getDeclaredField(name);
                found.setAccessible(true);
                return found;
            } catch (NoSuchFieldException ignored) {
                // keep walking up
            }
        }
        throw new NoSuchFieldException(name);
    }
}
