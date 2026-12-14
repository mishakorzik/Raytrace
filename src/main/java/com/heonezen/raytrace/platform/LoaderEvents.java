package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.protocol.NativeProtocol;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

// NeoForge's game event bus, reached by name: the bus, its priority enum and the listener call are looked up at runtime, so one
// jar fits every NeoForge version. The listener is a plain Consumer, which the bus takes as it is - no proxy is needed, because
// the overload used here names the event class itself instead of asking the bus to infer it from the listener.
public final class LoaderEvents {

    // What a listener does with an event.
    @FunctionalInterface
    public interface Listener {
        void handle(Object event) throws Throwable;
    }

    private static final Object BUS = bus();
    private static final Method ADD = add();
    private static final Object NORMAL = priority();

    private LoaderEvents() {}

    private static ClassLoader loader() {
        return LoaderEvents.class.getClassLoader();
    }

    private static Object bus() {
        try {
            return Class.forName("net.neoforged.neoforge.common.NeoForge", true, loader()).getField("EVENT_BUS").get(null);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException exception) {
            return null;
        }
    }

    // IEventBus.addListener(EventPriority, boolean, Class, Consumer): the only overload that names the event type itself, which a
    // lambda cannot carry (its generic signature is erased).
    private static Method add() {
        if (BUS == null) {
            return null;
        }
        for (Method method : BUS.getClass().getMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (method.getName().equals("addListener") && parameters.length == 4 && parameters[0].isEnum() && parameters[1] == boolean.class && parameters[2] == Class.class && parameters[3] == Consumer.class) {
                return method;
            }
        }
        return null;
    }

    private static Object priority() {
        try {
            for (Object constant : Class.forName("net.neoforged.bus.api.EventPriority", true, loader()).getEnumConstants()) {
                if ("NORMAL".equals(((Enum<?>) constant).name())) {
                    return constant;
                }
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException exception) {
            // reported by problem()
        }
        return null;
    }

    // Which loader's bus was found, for the start-up log.
    public static String loaderName() {
        return "NeoForge";
    }

    // Why events cannot be registered at all, or null.
    public static String problem() {
        if (BUS == null) {
            return "NeoForge's event bus (NeoForge.EVENT_BUS) was not found";
        }
        if (ADD == null) {
            return "IEventBus.addListener(EventPriority, boolean, Class, Consumer) was not found";
        }
        return NORMAL == null ? "EventPriority.NORMAL was not found" : null;
    }

    // Registers a listener on the first of these event classes found. Returns null when it is registered, otherwise why not.
    // Cancelled events are not delivered: a cancelled break or click changed nothing, so there is nothing to show for it.
    public static String listen(String[] classNames, Listener listener) {
        String problem = problem();
        if (problem != null) {
            return problem;
        }
        Class<?> event = null;
        for (String className : classNames) {
            try {
                event = Class.forName(className, false, loader());
                break;
            } catch (ClassNotFoundException | LinkageError missing) {
                // next name
            }
        }
        if (event == null) {
            return String.join(" / ", classNames) + " was not found";
        }
        String name = event.getSimpleName();
        AtomicBoolean failureLogged = new AtomicBoolean();
        Consumer<Object> consumer = value -> {
            try {
                listener.handle(value);
            } catch (Throwable throwable) {
                // One failing listener must never break the server's own handling of the event.
                if (failureLogged.compareAndSet(false, true)) {
                    Log.warning("Raytrace failed to handle " + name + " (further failures of it are not logged)", throwable);
                }
            }
        };
        try {
            ADD.invoke(BUS, NORMAL, Boolean.FALSE, event, consumer);
            return null;
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return name + " could not be registered: " + exception;
        }
    }

    public static String listen(String className, Listener listener) {
        return listen(new String[]{className}, listener);
    }

    // Whether a tick event starts the tick: the Pre events do, the single event of 20.2 - 20.4 carries a phase instead.
    public static boolean isTickStart(Object event) {
        if (event == null || !NativeProtocol.hasMember(event.getClass(), "phase")) {
            return true;
        }
        Object phase = NativeProtocol.get(event, "phase");
        return phase == null || "START".equals(String.valueOf(phase));
    }
}
