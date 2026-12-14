import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

plugins {
    java
    id("com.gradleup.shadow") version "9.6.1"
}

group = "com.heonezen"
version = "1.0.6"

// One jar for Minecraft 1.18 - 26.x: compiled for Java 17 (what 1.18 - 1.20.4 run on, see options.release below) and against no
// Minecraft version at all. Every game class is reached by name at runtime, so nothing here depends on one game version.

repositories {
    mavenCentral()
    maven("https://maven.fabricmc.net/") { name = "Fabric" }
    maven("https://libraries.minecraft.net/") { name = "Minecraft libraries" }
}

val shade: Configuration = configurations.create("shade")

dependencies {
    // All of these ship with Fabric or the game itself: compiled against, never bundled.
    compileOnly("net.fabricmc:fabric-loader:0.16.14")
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
    testImplementation("net.fabricmc:fabric-loader:0.16.14")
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
    filesMatching(listOf("fabric.mod.json", "raytrace/build.properties")) {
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
    archiveBaseName.set("Raytrace-Fabric")
    archiveClassifier.set("")
    configurations = listOf(shade)
    relocate("org.yaml.snakeyaml", "com.heonezen.raytrace.lib.snakeyaml")
    from("LICENSE") { rename { "LICENSE_Raytrace" } }
    exclude("META-INF/maven/**", "META-INF/versions/**", "module-info.class", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    manifest {
        attributes(
            "Implementation-Title" to "Raytrace",
            "Implementation-Version" to project.version,
        )
    }
}

tasks.assemble {
    dependsOn(tasks.shadowJar)
}
