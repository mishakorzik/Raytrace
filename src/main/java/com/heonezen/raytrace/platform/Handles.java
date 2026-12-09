package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.util.Mappings;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

// Method handles onto game members by their Mojang names. Every lookup returns null instead of throwing, so a member a version
// does not have disables only what needs it. Handles kept in static final fields are inlined by the JIT like direct calls.
public final class Handles {

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

    private Handles() {}

    // A class by its Mojang name, or null (not initialised here).
    public static Class<?> type(String mojangName) {
        return Mappings.optionalClass(mojangName);
    }

    // The first of these names that is an instance method of owner (or a superclass/interface) with these parameters, typed to
    // generic (receiver first), or null.
    public static MethodHandle virtual(Class<?> owner, MethodType generic, Class<?>[] parameters, String... names) {
        if (owner == null || parameters == null) {
            return null;
        }
        for (Class<?> parameter : parameters) {
            if (parameter == null) {
                return null;
            }
        }
        for (String name : names) {
            try {
                Method method = Mappings.anyMethod(owner, name, parameters);
                if (Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                return LOOKUP.unreflect(method).asType(generic);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // try the next name
            }
        }
        return null;
    }

    // A no-argument instance method, typed to generic, or null.
    public static MethodHandle getter(Class<?> owner, MethodType generic, String... names) {
        return virtual(owner, generic, new Class<?>[0], names);
    }

    // A static method, typed to generic, or null.
    public static MethodHandle staticMethod(Class<?> owner, MethodType generic, Class<?>[] parameters, String... names) {
        if (owner == null || parameters == null) {
            return null;
        }
        for (Class<?> parameter : parameters) {
            if (parameter == null) {
                return null;
            }
        }
        for (String name : names) {
            try {
                Method method = Mappings.anyMethod(owner, name, parameters);
                if (!Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                return LOOKUP.unreflect(method).asType(generic);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // try the next name
            }
        }
        return null;
    }

    // A getter for the first of these instance fields of owner (or a superclass), typed to generic, or null.
    public static MethodHandle fieldGetter(Class<?> owner, MethodType generic, String... names) {
        if (owner == null) {
            return null;
        }
        for (String name : names) {
            try {
                Field field = Mappings.anyField(owner, name);
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                return LOOKUP.unreflectGetter(field).asType(generic);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // try the next name
            }
        }
        return null;
    }

    // The value of a static field, or null.
    public static Object staticValue(Class<?> owner, String... names) {
        if (owner == null) {
            return null;
        }
        for (String name : names) {
            try {
                Field field = Mappings.anyField(owner, name);
                if (Modifier.isStatic(field.getModifiers())) {
                    return field.get(null);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                // try the next name
            }
        }
        return null;
    }

    // The value of a static field of the class with this Mojang name, or null.
    public static Object staticValue(String mojangClass, String... names) {
        return staticValue(type(mojangClass), names);
    }
}
