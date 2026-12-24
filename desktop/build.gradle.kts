import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

// The phone app's plain-Kotlin logic (matching, grouping, Deezer, server protocol, free catalogs) is shared as is.
sourceSets.main {
    kotlin.srcDir("../app/src/main/java")
    kotlin.include(
        "io/github/realkhfan/onda/core/**",
        "io/github/realkhfan/onda/data/Http.kt",
        "io/github/realkhfan/onda/data/Deezer.kt",
        "io/github/realkhfan/onda/data/Subsonic.kt",
        "io/github/realkhfan/onda/data/FreeCatalogs.kt",
        "io/github/realkhfan/onda/data/FullCopies.kt",
        "io/github/realkhfan/onda/data/Lrclib.kt",
        "io/github/realkhfan/onda/data/Itunes.kt",
        "io/github/realkhfan/onda/data/ListenBrainz.kt",
        "io/github/realkhfan/onda/data/Matcher.kt",
        "io/github/realkhfan/onda/data/Overrides.kt",
        "io/github/realkhfan/onda/data/ListHistory.kt",
        "io/github/realkhfan/onda/data/ProblemLog.kt",
        "io/github/realkhfan/onda/data/Covers.kt",
        "io/github/realkhfan/onda/data/SpotifyLookup.kt",
        "io/github/realkhfan/onda/data/OwnLyrics.kt",
        "io/github/realkhfan/onda/data/DriveLists.kt",
        "io/github/realkhfan/onda/desktop/**",
    )
}

// The AI-artist list ships in the phone app's assets; the desktop uses the same file.
sourceSets.main { resources.srcDir("../app/src/main/assets") }

dependencies {
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.9.0")
    implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3") // the last version; its icons stay as they are
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("org.json:json:20240303")
    implementation("org.freedesktop.gstreamer:gst1-java-core:1.4.0") // playback through the system's GStreamer
    implementation("net.jthink:jaudiotagger:3.0.1") // reads tags and covers from your files
    implementation("com.github.hypfvieh:dbus-java-core:5.2.2") // MPRIS: media keys and the desktop's media controls
    implementation("com.github.hypfvieh:dbus-java-transport-native-unixsocket:5.2.2")
    implementation("org.slf4j:slf4j-nop:2.0.17") // dbus-java logs through SLF4J; nothing to log
    implementation("io.coil-kt.coil3:coil-compose:3.1.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.1.0")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.compose.ui:ui-test-junit4:1.10.3") // settings and lyrics controls checked by what they show
}

compose.desktop {
    application {
        mainClass = "io.github.realkhfan.onda.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Rpm)
            packageName = "Onda"
            packageVersion = "0.37.0"
            description = "Privacy-first music player"
            modules("java.instrument", "jdk.unsupported", "jdk.security.auth", "jdk.crypto.ec", "java.naming", "java.sql", "jdk.httpserver")
            linux { iconFile.set(project.file("src/main/resources/onda.png")) }
        }
    }
}

// jpackage's Linux launcher can crash before Java starts (see packaging/Onda): a small script starts the bundled Java instead.
tasks.matching { it.name == "createDistributable" }.configureEach {
    val jdk = File(compose.desktop.application.javaHome) // the JDK running the build unless one is set
    val script = project.file("packaging/Onda")
    val app = layout.buildDirectory.dir("compose/binaries/main/app/Onda")
    doLast {
        val dir = app.get().asFile
        val version = { home: File -> home.resolve("release").readLines().first { it.startsWith("JAVA_VERSION=") } }
        check(version(jdk) == version(dir.resolve("lib/runtime"))) { "bin/java must come from the JDK that made the runtime" }
        jdk.resolve("bin/java").copyTo(dir.resolve("lib/runtime/bin/Onda"), overwrite = true).setExecutable(true, false)
        script.copyTo(dir.resolve("bin/Onda"), overwrite = true).setExecutable(true, false)
        dir.resolve("lib/libapplauncher.so").delete()
    }
}
