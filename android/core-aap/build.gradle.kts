// Android Auto Protocol (AAP) head unit client. Plain JVM code, so it also runs on a desktop over `adb forward`.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    api(project(":core-protocol"))
    testImplementation(libs.junit)
}

// A stand-in for Android Auto, to try the app or the desktop runner without a phone: see FakeAndroidAuto.kt.
tasks.register<JavaExec>("fakeAndroidAuto") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.tesmaps.aap.FakeAndroidAuto")
}
