val samsungSensorAars = file("libs")
    .listFiles { f -> f.isFile && f.name.startsWith("samsung-health-sensor-api") && f.name.endsWith(".aar") }
    ?.toList()
    .orEmpty()
val hasSamsungSensorSdk = samsungSensorAars.isNotEmpty()

plugins {
    id("com.android.application")
    id("kotlin-android")
}

android {
    namespace = "wtf.openstrap.openstrap_edge.watch"
    compileSdk = 35

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            java.directories.add(if (hasSamsungSensorSdk) "src/samsungSensor/kotlin" else "src/noSamsungSensor/kotlin")
        }
    }

    defaultConfig {
        // Must match the phone app's applicationId for Wearable Data Layer routing.
        applicationId = "wtf.openstrap.openstrap_edge"
        minSdk = 30 // Wear OS 3+ (Galaxy Watch 4 and later)
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("boolean", "HAS_SAMSUNG_SENSOR_SDK", hasSamsungSensorSdk.toString())
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    if (samsungSensorAars.isNotEmpty()) {
        implementation(files(samsungSensorAars))
    }
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.android.gms:play-services-wearable:18.2.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
