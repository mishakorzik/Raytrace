package net.neoforged.fml.common;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

// A compile-time stand-in for NeoForge's own @Mod. The real annotation is on the classpath at runtime on every NeoForge version,
// and this copy is never put in the jar: the class file only records the annotation's name, which the loader resolves itself.
// Only the members this mod uses are declared.
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Mod {
    String value();
}
