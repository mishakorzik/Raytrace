package com.heonezen.raytrace;

import com.heonezen.raytrace.platform.LoaderEvents;
import com.heonezen.raytrace.platform.Permissions;
import com.heonezen.raytrace.util.Mappings;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// What NeoForge demands of a mod class, checked without a game: FML instantiates the class itself, so the shape of the class and
// the annotation on it are the contract. A change that breaks either would only show up as a server that refuses to start.
class EntryPointTest {

    @Test
    void theEntryPointIsAModClass() {
        Constructor<?>[] constructors = NeoForgeEntry.class.getConstructors();
        assertEquals(1, constructors.length, "FML requires exactly one public constructor");
        assertEquals(0, constructors[0].getParameterCount(), "it must take no arguments");
        assertTrue(Modifier.isFinal(NeoForgeEntry.class.getModifiers()));
        net.neoforged.fml.common.Mod annotation = NeoForgeEntry.class.getAnnotation(net.neoforged.fml.common.Mod.class);
        assertNotNull(annotation, "@Mod must be on the class, or the loader never finds the mod");
        assertEquals("raytrace", annotation.value(), "the id must match the metadata");
    }

    @Test
    void theSharedEntryPointIsNotAModClassItself() {
        // It carries no @Mod on purpose: the loader-specific subclass does.
        assertEquals(0, RaytraceEntryPoint.class.getAnnotations().length);
    }

    @Test
    void eventsReportTheirAbsenceInsteadOfThrowing() {
        // No loader on the test classpath: every lookup must fail softly, so the mod can say what is missing.
        assertNotNull(LoaderEvents.problem());
        assertNotNull(LoaderEvents.listen("net.neoforged.neoforge.event.server.ServerStartedEvent", event -> { }));
    }

    @Test
    void aTickEventWithoutAPhaseCountsAsTheStartOfTheTick() {
        // 20.6 and newer split the tick into Pre and Post; 20.2 - 20.4 carry a phase field instead.
        assertTrue(LoaderEvents.isTickStart(new Object()));
        assertTrue(LoaderEvents.isTickStart(null));
    }

    @Test
    void permissionsReportTheirAbsenceInsteadOfThrowing() {
        assertNotNull(Permissions.problem());
        assertNotNull(Permissions.registerNodes(new Object()), "without the API the nodes cannot be made");
        assertTrue(Permissions.describe().contains("operator level 2"));
    }

    @Test
    void theGameVersionIsUnknownWithoutALoader() {
        assertEquals("unknown", Mappings.gameVersion());
    }
}
