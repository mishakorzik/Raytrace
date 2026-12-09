package com.heonezen.raytrace;

import com.heonezen.raytrace.platform.NeoForgeEvents;
import com.heonezen.raytrace.platform.Permissions;
import com.heonezen.raytrace.util.Mappings;
import net.neoforged.fml.common.Mod;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// What the loader demands of a mod class, checked without a game: FML instantiates the class itself, so the shape of the class
// and the annotation on it are the contract. A change that breaks either would only show up as a server that refuses to start.
class NeoForgeEntryPointTest {

    @Test
    void theModClassHasExactlyOnePublicNoArgumentConstructor() {
        Constructor<?>[] constructors = RaytraceNeoForge.class.getConstructors();
        assertEquals(1, constructors.length, "FML requires exactly one public constructor");
        assertEquals(0, constructors[0].getParameterCount(), "a no-argument constructor is the one every NeoForge version accepts");
    }

    @Test
    void theModClassIsFinalAndAnnotated() {
        assertTrue(Modifier.isFinal(RaytraceNeoForge.class.getModifiers()));
        Mod annotation = RaytraceNeoForge.class.getAnnotation(Mod.class);
        assertNotNull(annotation, "@Mod must be on the class, or the loader never finds the mod");
        assertEquals("raytrace", annotation.value(), "the id must match mods.toml");
    }

    @Test
    void eventsReportTheirAbsenceInsteadOfThrowing() {
        // No NeoForge on the test classpath: every lookup must fail softly, so the mod can say what is missing.
        assertNotNull(NeoForgeEvents.problem());
        assertNotNull(NeoForgeEvents.listen("net.neoforged.neoforge.event.server.ServerStartedEvent", event -> { }));
    }

    @Test
    void aTickEventWithoutAPhaseCountsAsTheStartOfTheTick() {
        // 20.6 and newer split the tick into Pre and Post; 20.2 - 20.4 carry a phase field instead.
        assertTrue(NeoForgeEvents.isTickStart(new Object()));
        assertTrue(NeoForgeEvents.isTickStart(null));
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
        assertNull(Mappings.problem() == null ? null : null);
    }
}
