import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

plugins {
    java
}

group = "com.heonezen"
version = "1.0.6"

// The plugin is compiled against the 1.20.4 API on Java 17: the newest API that still runs on Java 17. Newer calls sit in compat
// and are used only when the server has them. -PpaperVersion=1.21.11-R0.1-SNAPSHOT -PjavaRelease=21 builds against the newest.
val paperVersion = (findProperty("paperVersion") as String?) ?: "1.20.4-R0.1-SNAPSHOT"
val javaRelease = ((findProperty("javaRelease") as String?) ?: "17").toInt()

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/") { name = "PaperMC" }
}

dependencies {
    // The server provides both: compiled against, never bundled.
    compileOnly("io.papermc.paper:paper-api:$paperVersion")
    compileOnly("io.netty:netty-all:4.1.107.Final")

    // The unit tests run against the same API, as Maven's "provided" scope did.
    testImplementation("io.papermc.paper:paper-api:$paperVersion")
    testImplementation("io.netty:netty-all:4.1.107.Final")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(javaRelease)
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial,-processing"))
}

val buildStamp: String = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
// Captured while configuring: the resource expansion runs at execution time, where reading Task.project is deprecated.
val modVersion: String = project.version.toString()

tasks.processResources {
    inputs.property("version", modVersion)
    inputs.property("built", buildStamp)
    filesMatching(listOf("plugin.yml", "build.properties")) {
        expand("version" to modVersion, "built" to buildStamp)
    }
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1g"
}

tasks.jar {
    archiveBaseName.set("Raytrace")
    from("LICENSE") { rename { "LICENSE_Raytrace" } }
    manifest {
        attributes(
            // Server internals are named the Mojang way: Paper must not remap this plugin.
            "paperweight-mappings-namespace" to "mojang",
            "Implementation-Title" to "Raytrace",
            "Implementation-Version" to project.version,
        )
    }
}
