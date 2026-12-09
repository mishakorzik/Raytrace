package com.heonezen.raytrace.platform;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;

// Coloured one-line replies to a command source, on every version: Component.nullToEmpty(text).copy().withStyle(colour), sent
// with sendSystemMessage (1.19.1+) or sendSuccess(Component, false) before.
public final class Messages {

    public enum Colour { GRAY, GREEN, RED }

    private static final MethodType OBJ_TO_OBJ = MethodType.methodType(Object.class, Object.class);

    private static final Class<?> COMPONENT = Handles.type("net.minecraft.network.chat.Component");
    private static final Class<?> MUTABLE = Handles.type("net.minecraft.network.chat.MutableComponent");
    private static final Class<?> FORMATTING = Handles.type("net.minecraft.ChatFormatting");
    private static final Class<?> SOURCE = Handles.type("net.minecraft.commands.CommandSourceStack");
    private static final MethodHandle TEXT = Handles.staticMethod(COMPONENT, MethodType.methodType(Object.class, String.class), new Class<?>[]{String.class}, "nullToEmpty");
    private static final MethodHandle COPY = Handles.getter(COMPONENT, OBJ_TO_OBJ, "copy");
    private static final MethodHandle STYLE = Handles.virtual(MUTABLE, MethodType.methodType(Object.class, Object.class, Object.class), new Class<?>[]{FORMATTING}, "withStyle");
    private static final MethodHandle SYSTEM = Handles.virtual(SOURCE, MethodType.methodType(void.class, Object.class, Object.class), new Class<?>[]{COMPONENT}, "sendSystemMessage");
    private static final MethodHandle SUCCESS = Handles.virtual(SOURCE, MethodType.methodType(void.class, Object.class, Object.class, boolean.class), new Class<?>[]{COMPONENT, boolean.class}, "sendSuccess");

    private Messages() {}

    // Why replies cannot be sent, or null.
    public static String problem() {
        if (TEXT == null || COPY == null || STYLE == null || FORMATTING == null) {
            return "Component.nullToEmpty / copy / MutableComponent.withStyle or ChatFormatting was not found";
        }
        if (SYSTEM == null && SUCCESS == null) {
            return "CommandSourceStack.sendSystemMessage / sendSuccess was not found";
        }
        return null;
    }

    public static void send(Object source, String text, Colour colour) {
        if (source == null || TEXT == null) {
            return;
        }
        try {
            Object component = (Object) TEXT.invokeExact(text);
            if (COPY != null && STYLE != null && FORMATTING != null) {
                Object formatting = Handles.staticValue(FORMATTING, colour.name());
                if (formatting != null) {
                    component = (Object) STYLE.invokeExact((Object) COPY.invokeExact(component), formatting);
                }
            }
            if (SYSTEM != null) {
                SYSTEM.invokeExact(source, component);
            } else if (SUCCESS != null) {
                SUCCESS.invokeExact(source, component, false);
            }
        } catch (Throwable throwable) {
            Log.fine("Could not send a command reply", throwable);
        }
    }
}
