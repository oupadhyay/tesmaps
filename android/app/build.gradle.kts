plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Bundles the built web client (`pnpm build` in web/) so the phone can serve it.
val webAssets = layout.buildDirectory.dir("generated/webAssets")
val bundleWebClient by tasks.registering(Sync::class) {
    val dist = rootProject.file("web/dist")
    from(dist)
    into(webAssets.map { it.dir("web") })
    doFirst {
        if (!dist.resolve("index.html").isFile) logger.warn("web/dist is missing: the APK will not contain the web client")
    }
}
tasks.named("preBuild") { dependsOn(bundleWebClient) }

android {
    namespace = "com.tesmaps.app"

    sourceSets.getByName("main").assets.srcDir(webAssets)
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tesmaps.app"
        minSdk = 30
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0-road-sign"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":core-net"))
    implementation(project(":core-aap"))
    implementation(project(":core-audio"))
    implementation(project(":core-telemetry"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}
