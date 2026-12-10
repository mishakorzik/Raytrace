package com.heonezen.raytrace.platform;

import com.heonezen.raytrace.protocol.NativeProtocol;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

// The loader's game event bus, reached by name. There are two shapes to cover:
//
//   - one global bus (Forge up to 1.21.5): IEventBus.addListener(EventPriority, boolean, Class, Consumer), the only
//     overload that names the event type itself, which a lambda cannot carry (its generic signature is erased);
//   - one typed bus per event (Forge 26.x): a static BUS field on the event class, and addListener(Consumer) - the bus already
//     knows its event type, so nothing has to be named.
//
// Every event is looked up by a list of names that covers both loaders.
public final class LoaderEvents {

    // What a listener does with an event.
    @FunctionalInterface
    public interface Listener {
        void handle(Object event) throws Throwable;
    }

    private static final String[] BUS_CLASSES = {
            "net.minecraftforge.common.MinecraftForge"
    };
    private static final String[] PRIORITY_CLASSES = {
            "net.minecraftforge.eventbus.api.EventPriority"
    };
    // Present only on Forge 26.x, where each event carries its own bus.
    private static final boolean PER_EVENT_BUS = present("net.minecraftforge.eventbus.api.bus.EventBus");

    private static final Object BUS = bus();
    private static final Method ADD = add();
    private static final Object NORMAL = priority();

    private LoaderEvents() {}

    private static ClassLoader loader() {
        return LoaderEvents.class.getClassLoader();
    }

    private static boolean present(String className) {
        try {
            Class.forName(className, false, loader());
            return true;
        } catch (ClassNotFoundException | LinkageError missing) {
            return false;
        }
    }

    private static Object bus() {
        for (String className : BUS_CLASSES) {
            try {
                return Class.forName(className, true, loader()).getField("EVENT_BUS").get(null);
            } catch (ReflectiveOperationException | LinkageError | RuntimeException missing) {
                // the other loader
            }
        }
        return null;
    }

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
        for (String className : PRIORITY_CLASSES) {
            try {
                for (Object constant : Class.forName(className, true, loader()).getEnumConstants()) {
                    if ("NORMAL".equals(((Enum<?>) constant).name())) {
                        return constant;
                    }
                }
            } catch (ReflectiveOperationException | LinkageError | RuntimeException missing) {
                // the other loader
            }
        }
        return null;
    }

    // Whether the one-global-bus shape is available.
    private static boolean globalBus() {
        return BUS != null && ADD != null && NORMAL != null;
    }

    // The typed bus an event class carries on Forge 26.x, or null.
    private static Object ownBus(Class<?> event) {
        if (!PER_EVENT_BUS) {
            return null;
        }
        try {
            Field field = event.getField("BUS");
            if (!Modifier.isStatic(field.getModifiers())) {
                return null;
            }
            Object bus = field.get(null);
            return bus != null && bus.getClass().getName().startsWith("net.minecraftforge.eventbus") ? bus : null;
        } catch (ReflectiveOperationException | RuntimeException missing) {
            return null;
        }
    }

    // addListener(Consumer) on a typed bus: one argument, and that argument a Consumer.
    private static Method addConsumer(Class<?> busClass) {
        for (Method method : busClass.getMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (method.getName().equals("addListener") && parameters.length == 1 && parameters[0] == Consumer.class) {
                return method;
            }
        }
        return null;
    }

    // Which loader's bus was found, for the start-up log.
    public static String loaderName() {
        return BUS != null || PER_EVENT_BUS ? "Forge" : "unknown";
    }

    // Why events cannot be registered at all, or null.
    public static String problem() {
        if (globalBus() || PER_EVENT_BUS) {
            return null;
        }
        return "neither the loader's event bus nor the per-event buses were found";
    }

    // Registers a listener on the first of these event classes found. Returns null when it is registered, otherwise why not.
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
            if (globalBus()) {
                ADD.invoke(BUS, NORMAL, Boolean.FALSE, event, consumer);
                return null;
            }
            Object own = ownBus(event);
            Method add = own == null ? null : addConsumer(own.getClass());
            if (add == null) {
                return name + " has no bus this loader can register on";
            }
            add.invoke(own, consumer);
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
