plugins {
    kotlin("jvm") version "2.2.21"
    `java-library`
}

group = "org.openosc"
version = "1.0"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

tasks.test {
    useJUnit()
    // Native DSP tests run when the host build of dsp/ exists (cmake -S dsp -B dsp/build-host).
    val hostLib = rootDir.resolve("../dsp/build-host")
    if (hostLib.exists()) systemProperty("java.library.path", hostLib.absolutePath)
    // FirmwareEmulatorTest runs against tools/firmware-emulator when OPENOSC_EMULATOR names its binary.
    System.getenv("OPENOSC_EMULATOR")?.let { systemProperty("openosc.emulator", it) }
    System.getenv("OPENOSC_EMULATOR_706")?.let { systemProperty("openosc.emulator706", it) }
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Bench tools that are not part of the library: ./gradlew -p core fakeMeter --args="..."
val tools: SourceSet = sourceSets.create("tools") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations[tools.implementationConfigurationName].extendsFrom(configurations.api.get())

tasks.register<JavaExec>("fakeMeter") {
    group = "application"
    description = "Serves the demo instrument on TCP 5025 as a pretend meter (see FakeMeterServer.kt)."
    classpath = tools.runtimeClasspath
    mainClass.set("org.openosc.core.tools.FakeMeterServerKt")
    standardInput = System.`in`
}
