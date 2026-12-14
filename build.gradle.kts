import java.io.File
import java.util.jar.Attributes
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

plugins {
    java
    id("com.gradleup.shadow") version "9.6.1"
}

group = "com.heonezen"
version = "1.0.6"

// This folder builds the NeoForge jar.
val jarName = "Raytrace-NeoForge"

// One jar for NeoForge on Minecraft 1.20.2 - 26.3: compiled for Java 17 (what 1.20.2 - 1.20.4 run on, see options.release below)
// and against no Minecraft version at all. Every game class is reached by name at runtime, so nothing here depends on one game
// version. The only NeoForge type named at compile time is @Mod, and that comes from the stub source set, which is never shipped.

repositories {
    mavenCentral()
    maven("https://libraries.minecraft.net/") { name = "Minecraft libraries" }
}

val stubs: SourceSet = sourceSets.create("stubs")

val shade: Configuration = configurations.create("shade")

dependencies {
    // All of these ship with NeoForge or the game itself: compiled against, never bundled.
    compileOnly("io.netty:netty-all:4.1.97.Final")
    compileOnly("com.mojang:brigadier:1.0.18")
    compileOnly("org.apache.logging.log4j:log4j-api:2.19.0")
    compileOnly("it.unimi.dsi:fastutil:8.5.12")

    // The YAML reader for config.yml: bundled and relocated, so it never clashes with another mod's copy.
    shade("org.yaml:snakeyaml:2.2")
    implementation("org.yaml:snakeyaml:2.2")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("io.netty:netty-all:4.1.97.Final")
    testImplementation("org.apache.logging.log4j:log4j-api:2.19.0")
    testImplementation("org.apache.logging.log4j:log4j-core:2.19.0")
    testImplementation("it.unimi.dsi:fastutil:8.5.12")
    testImplementation("com.mojang:brigadier:1.0.18")
}

// @Mod is compiled against the stub, so the mod class carries the annotation without the build depending on a NeoForge version.
sourceSets.main {
    compileClasspath += stubs.output
}

sourceSets.test {
    compileClasspath += stubs.output
    runtimeClasspath += stubs.output
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(17)
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial,-processing", "-Werror"))
}

val buildStamp: String = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
// Captured while configuring: the resource expansion runs at execution time, where reading Task.project is deprecated.
val modVersion: String = project.version.toString()

tasks.processResources {
    inputs.property("version", modVersion)
    inputs.property("built", buildStamp)
    filesMatching(listOf("META-INF/mods.toml", "META-INF/neoforge.mods.toml", "raytrace/build.properties")) {
        expand("version" to modVersion, "built" to buildStamp)
    }
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1g"
}

tasks.jar {
    // The plain jar is not the mod: the shadow jar below is.
    archiveClassifier.set("plain")
}

tasks.shadowJar {
    archiveBaseName.set(jarName)
    archiveClassifier.set("")
    configurations = listOf(shade)
    relocate("org.yaml.snakeyaml", "com.heonezen.raytrace.lib.snakeyaml")
    // Dependency manifests are not merged in: SnakeYAML's says Multi-Release: true, and a jar that claims it without a
    // META-INF/versions directory makes NeoForge 20.2 / 20.4 (securejarhandler 1.x) refuse to start.
    exclude("META-INF/maven/**", "META-INF/versions/**", "META-INF/MANIFEST.MF", "module-info.class", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    from("LICENSE") { rename { "LICENSE_Raytrace" } }
    manifest {
        attributes(
            "Implementation-Title" to "Raytrace",
            "Implementation-Version" to project.version,
            // SnakeYAML's manifest says Multi-Release: true, and shadow copies that over. The multi-release part of it is
            // excluded above, so the flag is a lie - and NeoForge 20.2 / 20.4 (securejarhandler 1.x) refuses to start on a jar
            // that claims it without a META-INF/versions directory.
            "Multi-Release" to "false",
        )
    }
}

// Shadow merges the dependency manifests into the jar's own, and SnakeYAML's says Multi-Release: true. Its multi-release part
// is excluded above, so the flag is a lie - and NeoForge 20.2 / 20.4 (securejarhandler 1.x) refuses to start on a jar that
// claims it without a META-INF/versions directory. The attribute is dropped from the finished jar.
tasks.shadowJar {
    doLast {
        val jar = archiveFile.get().asFile
        val source = ZipFile(jar)
        val manifest = source.getInputStream(source.getEntry("META-INF/MANIFEST.MF")).use { Manifest(it) }
        manifest.mainAttributes.remove(Attributes.Name("Multi-Release"))
        val entries = source.entries().toList()
        val temp = File(jar.parentFile, jar.name + ".tmp")
        ZipOutputStream(temp.outputStream().buffered()).use { out ->
            out.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            manifest.write(out)
            out.closeEntry()
            for (entry in entries) {
                if (entry.name == "META-INF/MANIFEST.MF") {
                    continue
                }
                out.putNextEntry(ZipEntry(entry.name))
                if (!entry.isDirectory) {
                    source.getInputStream(entry).use { it.copyTo(out) }
                }
                out.closeEntry()
            }
        }
        source.close()
        if (!temp.renameTo(jar)) {
            jar.delete()
            temp.renameTo(jar)
        }
    }
}

tasks.assemble {
    dependsOn(tasks.shadowJar)
}
