package com.heonezen.raytrace.platform;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.concurrent.atomic.AtomicBoolean;

// Fabric API events, registered without naming a single game class: the event is found by name, its listener interface from the
// event field's type, and the listener is a proxy of that interface. The interfaces' methods carry game types (intermediary names
// on 1.18 - 1.21.11, Mojang's on 26.x), which only the proxy, made at runtime, ever sees.
public final class FabricEvents {

    // What a listener does with the event's arguments; its result is returned to Fabric (null for void events).
    @FunctionalInterface
    public interface Listener {
        Object handle(Object[] arguments) throws Throwable;
    }

    private FabricEvents() {}

    // Registers a listener on the first of these event fields found (class and field names tried in order).
    // Returns null when it is registered, otherwise why not. fallback is what a failing listener returns (null for void events).
    public static String listen(String[] classNames, String[] fieldNames, Object fallback, Listener listener) {
        ClassLoader loader = FabricEvents.class.getClassLoader();
        Field field = null;
        for (String className : classNames) {
            Class<?> holder;
            try {
                holder = Class.forName(className, true, loader);
            } catch (ClassNotFoundException | LinkageError missing) {
                continue;
            }
            for (String fieldName : fieldNames) {
                try {
                    Field candidate = holder.getField(fieldName);
                    if (Modifier.isStatic(candidate.getModifiers())) {
                        field = candidate;
                        break;
                    }
                } catch (NoSuchFieldException ignored) {
                    // next name
                }
            }
            if (field != null) {
                break;
            }
        }
        if (field == null) {
            return String.join(" / ", classNames) + "." + String.join(" / ", fieldNames) + " was not found";
        }
        try {
            Type type = field.getGenericType();
            if (!(type instanceof ParameterizedType parameterized) || !(parameterized.getActualTypeArguments()[0] instanceof Class<?> callback) || !callback.isInterface()) {
                return field.getDeclaringClass().getSimpleName() + "." + field.getName() + " has no listener interface";
            }
            Object event = field.get(null);
            String name = field.getDeclaringClass().getSimpleName() + "." + field.getName();
            Object proxy = Proxy.newProxyInstance(callback.getClassLoader(), new Class<?>[]{callback}, handler(name, fallback, listener));
            Method register = Class.forName("net.fabricmc.fabric.api.event.Event", true, loader).getMethod("register", Object.class);
            register.invoke(event, proxy);
            return null;
        } catch (Throwable throwable) {
            return field.getName() + " could not be registered: " + throwable;
        }
    }

    public static String listen(String className, String fieldName, Object fallback, Listener listener) {
        return listen(new String[]{className}, new String[]{fieldName}, fallback, listener);
    }

    private static InvocationHandler handler(String name, Object fallback, Listener listener) {
        AtomicBoolean failureLogged = new AtomicBoolean();
        return (proxy, method, arguments) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == arguments[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> "Raytrace listener for " + name;
                };
            }
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, arguments);
            }
            try {
                Object result = listener.handle(arguments == null ? new Object[0] : arguments);
                return result != null ? result : fallback;
            } catch (Throwable throwable) {
                // One failing listener must never break the server's own handling of the event.
                if (failureLogged.compareAndSet(false, true)) {
                    Log.warning("Raytrace failed to handle " + name + " (further failures of it are not logged)", throwable);
                }
                return fallback;
            }
        };
    }
}
