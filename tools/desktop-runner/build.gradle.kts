// Runs the phone's web page, WebSocket stream and Android Auto client on a desktop. See Main.kt.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

application {
    mainClass.set("com.tesmaps.desktop.MainKt")
}

// The same runner also has to build on older commits, see tools/perf/e2e.py.
val hasFlowControl = rootProject.file("android/core-aap/src/main/kotlin/com/tesmaps/aap/AapSession.kt").readText().contains("flowControl: Boolean")
// core-net is an Android library, but this part of it is plain Kotlin: the bridge to the Rust server.
val nativeBridge by tasks.registering(Sync::class) {
    from(rootProject.file("android/core-net/src/main/kotlin")) { include("com/tesmaps/net/WebTransportBridge.kt") }
    into(layout.buildDirectory.dir("nativeBridge"))
}
kotlin.sourceSets.named("main") {
    kotlin.srcDir(if (hasFlowControl) "src/flow/kotlin" else "src/before/kotlin")
    kotlin.srcDir(nativeBridge)
}

dependencies {
    implementation(project(":core-aap"))
    implementation(libs.androidx.annotation)
}
