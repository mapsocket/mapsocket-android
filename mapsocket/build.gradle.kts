import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}

group = "com.mapsocket"
version = "0.1.1"

android {
    namespace = "com.mapsocket"
    compileSdk = 35

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "SDK_VERSION", "\"${project.version}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        targetSdk = 35
        unitTests.isReturnDefaultValues = true
    }

    lint {
        targetSdk = 35
        abortOnError = true
        warningsAsErrors = false
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // Keep the metadata readable by apps (and React Native / Flutter hosts) still on Kotlin 1.9.
        languageVersion.set(KotlinVersion.KOTLIN_1_9)
        apiVersion.set(KotlinVersion.KOTLIN_1_9)
    }
}

tasks.withType<Test>().configureEach {
    // Lets the JDK's HttpURLConnection send PATCH in unit tests (Android's accepts it natively).
    jvmArgs(
        "--add-opens=java.base/java.net=ALL-UNNAMED",
        "--add-opens=java.base/sun.net.www.protocol.https=ALL-UNNAMED",
        "--add-opens=java.base/sun.net.www.protocol.http=ALL-UNNAMED",
    )
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    // Device attestation (opt-in `attestation` option). Only loaded when an app turns it on; adds no permissions.
    // Its minSdk is 24: the manifest's tools:overrideLibrary keeps the SDK on 23, and the SDK skips it below API 24.
    implementation("com.google.android.play:integrity:1.7.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    // android.jar only has stubs for org.json; the real implementation for JVM unit tests.
    testImplementation("org.json:json:20240303")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.mapsocket"
            artifactId = "mapsocket-android"
            version = project.version.toString()
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("MapSocket Android SDK")
                description.set("Location tracking, geofencing and trips for Android, backed by the MapSocket API.")
                url.set("https://mapsocket.com/docs/api/")
                licenses {
                    license {
                        name.set("MIT")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
            }
        }
    }
}
