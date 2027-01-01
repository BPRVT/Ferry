/**
 * Ferry for Windows.
 *
 * The AirPlay receiver itself is compiled straight from ../app/src/main/kotlin — the very same files
 * the Fire TV app ships. What differs on a PC is supplied here instead of being edited there:
 *
 *   src/main/kotlin/android/…              small stand-ins for the handful of Android classes the
 *                                          receiver calls (sound, mDNS, preferences)
 *   src/main/kotlin/com/ferry/receiver/…   replacements for the two files that are Android through
 *                                          and through (VideoDecoder, AirPlayVideoPlayer)
 *   src/main/kotlin/com/ferry/windows/…    the window and the app around it
 */
import org.gradle.internal.os.OperatingSystem

plugins {
    kotlin("jvm") version "1.9.23"
}

version = "1.0.0"

// Linux is supported for development and tests only; releases are built on Windows.
val onWindows = OperatingSystem.current().isWindows
val nativePlatform = if (onWindows) "windows-x86_64" else "linux-x86_64"

/** The Fire TV sources that are also part of the Windows app. Everything else there is Android UI. */
fun isShared(name: String): Boolean = when {
    name == "airplay/VideoDecoder.kt" || name == "airplay/AirPlayVideoPlayer.kt" -> false
    name.startsWith("airplay/") -> true
    else -> name in setOf(
        "service/ServiceState.kt",
        "util/AudioGain.kt", "util/Base64Util.kt", "util/Logger.kt",
        "util/LoudnessBoost.kt", "util/NetworkUtils.kt", "util/PcmFade.kt",
    )
}

val sharedRoot = "/app/src/main/kotlin/com/ferry/receiver/"

kotlin {
    sourceSets["main"].kotlin {
        srcDir("../app/src/main/kotlin")
        exclude { entry ->
            val path = entry.file.invariantSeparatorsPath
            !entry.isDirectory && sharedRoot in path && !isShared(path.substringAfter(sharedRoot))
        }
    }
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.8.1")   // Dispatchers.Main
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("com.googlecode.plist:dd-plist:1.28")
    implementation(files("../test-runner/libs/timber-4.7.1-classes.jar"))

    implementation("org.jmdns:jmdns:3.6.6")                  // mDNS, so no Bonjour install is needed
    implementation("org.slf4j:slf4j-nop:2.0.13")
    implementation("net.java.dev.jna:jna-platform:5.18.1")   // keeping the display awake

    // FFmpeg: H.264 video and AAC sound. Only this platform's binaries are bundled.
    implementation("org.bytedeco:ffmpeg:7.1.1-1.5.12")
    runtimeOnly("org.bytedeco:ffmpeg:7.1.1-1.5.12:$nativePlatform")
    runtimeOnly("org.bytedeco:javacpp:1.5.12:$nativePlatform")

    testImplementation("junit:junit:4.13.2")
}

// ─── Native code: the same FairPlay and ALAC sources the Fire TV app builds ──────────────────────

val nativeBuildDir = layout.buildDirectory.dir("native")
val nativeLibDir = nativeBuildDir.map { it.dir("lib") }

val configureNative by tasks.registering(Exec::class) {
    inputs.dir("native")
    inputs.dir("../app/src/main/cpp")
    outputs.file(nativeBuildDir.map { it.file("CMakeCache.txt") })
    commandLine(
        listOf(
            "cmake", "-S", file("native").path, "-B", nativeBuildDir.get().asFile.path,
            "-DCMAKE_BUILD_TYPE=Release",
            "-DJAVA_HOME_DIR=" + System.getProperty("java.home").replace('\\', '/'),
        ) + if (onWindows) listOf("-G", "MinGW Makefiles") else emptyList()
    )
}

val buildNative by tasks.registering(Exec::class) {
    dependsOn(configureNative)
    inputs.dir("native")
    inputs.dir("../app/src/main/cpp")
    outputs.dir(nativeLibDir)
    commandLine("cmake", "--build", nativeBuildDir.get().asFile.path, "--parallel", "4")
}

tasks.test {
    dependsOn(buildNative)
    useJUnit()
    systemProperty("java.library.path", nativeLibDir.get().asFile.path)
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        // On GitHub, put the receiver's own log in the build log: there is no other easy way to see it.
        showStandardStreams = System.getenv("CI") != null
    }
}

// ─── Running and packaging ───────────────────────────────────────────────────────────────────────

val mainClassName = "com.ferry.windows.MainKt"

tasks.register<JavaExec>("run") {
    description = "Runs Ferry without packaging it."
    dependsOn(buildNative)
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set(mainClassName)
    systemProperty("java.library.path", nativeLibDir.get().asFile.path)
}

/** Pretends to be an iPhone, for checking a packaged Ferry without one. See FakeIPhone. */
tasks.register<JavaExec>("fakeIPhone") {
    dependsOn(buildNative)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.ferry.windows.FakeIPhoneKt")
    systemProperty("java.library.path", nativeLibDir.get().asFile.path)
    args((findProperty("seconds") as String?) ?: "20")
}

/** Everything jpackage needs in one folder: our jar, its dependencies and the native libraries. */
val stage by tasks.registering(Sync::class) {
    dependsOn(buildNative)
    from(tasks.jar)
    from(configurations.runtimeClasspath)
    from(nativeLibDir) { include("*.dll", "*.so") }
    from("../LICENSE", "../NOTICE", "THIRD-PARTY.md")
    into(layout.buildDirectory.dir("stage"))
}

fun jpackage(type: String, output: String) = listOf(
    File(System.getProperty("java.home"), "bin/jpackage").path,
    "--type", type, "--name", "Ferry", "--app-version", version.toString(),
    "--vendor", "Ferry", "--description", "Ferry",
    "--dest", layout.buildDirectory.dir(output).get().asFile.path,
)

/** A folder holding Ferry.exe and its own Java runtime: unzip and run, nothing to install. */
val packageApp by tasks.registering(Exec::class) {
    dependsOn(stage)
    doFirst { delete(layout.buildDirectory.dir("app")) }
    commandLine(
        jpackage("app-image", "app") + listOf(
            "--input", layout.buildDirectory.dir("stage").get().asFile.path,
            "--main-jar", "ferry-windows-$version.jar",
            "--main-class", mainClassName,
            // jdk.unsupported is sun.misc.Unsafe, which JavaCPP and coroutines use.
            "--add-modules", "java.desktop,java.logging,java.xml,jdk.unsupported",
            "--java-options", "-Djava.library.path=\$APPDIR",
            "--java-options", "-Xmx512m",
            "--java-options", "-Dferry.version=$version",
            "--java-options", "-Dferry.directory=\$APPDIR",
            // If Java itself is brought down, its account of why goes beside the program. See Diagnostics.
            "--java-options", "-XX:ErrorFile=\$APPDIR/crash-%p.log",
            "--java-options", "-XX:-CreateCoredumpOnCrash",
        ) + if (onWindows) listOf("--icon", file("src/main/packaging/ferry.ico").path) else emptyList()
    )
}

/** The installer. Per-user, so it needs no administrator password. Requires the WiX 3 toolset. */
val packageInstaller by tasks.registering(Exec::class) {
    dependsOn(packageApp)
    doFirst { delete(layout.buildDirectory.dir("installer")) }
    commandLine(
        jpackage("exe", "installer") + listOf(
            "--app-image", layout.buildDirectory.dir("app/Ferry").get().asFile.path,
            "--win-per-user-install", "--win-menu", "--win-shortcut",
            // Fixed, so a newer installer replaces the older version instead of sitting beside it.
            "--win-upgrade-uuid", "5b0b8f0e-3c0e-4f55-9d4b-6f0f1c1d7a52",
        )
    )
}
