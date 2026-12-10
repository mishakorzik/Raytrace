package net.minecraftforge.fml.common;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

// A compile-time stand-in for Forge's own @Mod. The real annotation is
// on the classpath at runtime on every Forge version, and this copy is never put in the jar: the class file only records the
// annotation's name, which each loader resolves itself. The entry class carries both, so one jar loads on either loader.
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Mod {
    String value();
}
