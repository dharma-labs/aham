import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("org.jetbrains.compose") version "1.12.1"
}

kotlin {
    jvmToolchain(21)
}

val javafx = "21.0.4"

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)

    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
    implementation("com.github.TeamNewPipe:nanojson:e9d656ddb49a412a5a0a5d5ef20ca7ef09549996")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")

    // In-app playback: JavaFX media rendered inside a SwingPanel
    implementation("org.openjfx:javafx-base:$javafx:win")
    implementation("org.openjfx:javafx-graphics:$javafx:win")
    implementation("org.openjfx:javafx-controls:$javafx:win")
    implementation("org.openjfx:javafx-media:$javafx:win")
    implementation("org.openjfx:javafx-swing:$javafx:win")
}

compose.desktop {
    application {
        mainClass = "aham.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "AHAM"
            packageVersion = "1.0.0"
            modules("jdk.unsupported", "jdk.unsupported.desktop", "java.desktop")
            description = "AHAM desktop - a quieter way to watch"
        }
    }
}

tasks.register<JavaExec>("runWeb") {
    group = "application"
    description = "AHAM web UI + local extractor API"
    mainClass.set("aham.ServerKt")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = projectDir
}
