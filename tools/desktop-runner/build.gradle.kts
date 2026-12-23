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

dependencies {
    implementation(project(":core-aap"))
}
