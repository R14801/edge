allprojects {
    repositories {
        google()
        mavenCentral()
    }
    // Pin a single androidx.work version across ALL modules (incl. the workmanager
    // plugin). The workmanager 0.5.2 plugin pulls work-runtime-ktx:2.7.1 while the
    // newer transitive graph pulls work-runtime:2.8.1 — the mismatch duplicates
    // androidx.work.*Kt classes (CheckDuplicates failure) and breaks the plugin's
    // Kotlin compile. work-runtime-ktx:2.8.1 is a stub (ktx merged into runtime at
    // 2.8), so forcing both to 2.8.1 deduplicates cleanly.
    configurations.all {
        resolutionStrategy {
            force("androidx.work:work-runtime:2.8.1")
            force("androidx.work:work-runtime-ktx:2.8.1")
        }
    }
}

val newBuildDir: Directory =
    rootProject.layout.buildDirectory
        .dir("../../build")
        .get()
rootProject.layout.buildDirectory.value(newBuildDir)

subprojects {
    val newSubprojectBuildDir: Directory = newBuildDir.dir(project.name)
    project.layout.buildDirectory.value(newSubprojectBuildDir)
}
subprojects {
    project.evaluationDependsOn(":app")
}

// AGP 9 / Kotlin 2.4 enforce strict JVM target parity between Java and Kotlin
// tasks. Older Flutter plugins (e.g. flutter_timezone) set Java 11 while leaving
// Kotlin at its 1.8 default. Align each plugin's Kotlin target to its matching
// JavaCompile task without touching :app or :wear.
subprojects {
    if (project.name == "workmanager_android") {
        pluginManager.withPlugin("com.android.library") {
            if (!pluginManager.hasPlugin("org.jetbrains.kotlin.android") &&
                !pluginManager.hasPlugin("com.android.built-in-kotlin")
            ) {
                pluginManager.apply("org.jetbrains.kotlin.android")
            }
        }
    }
    if (project.name != "app" && project.name != "wear") {
        pluginManager.withPlugin("com.android.library") {
            extensions.findByType(
                com.android.build.api.variant.LibraryAndroidComponentsExtension::class.java,
            )?.finalizeDsl { ext ->
                if ((ext.compileSdk ?: 0) < 36) {
                    ext.compileSdk = 36
                }
            }
        }
        tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
            val matchingJavaName = name.replace("Kotlin", "JavaWithJavac")
            compilerOptions.jvmTarget.set(
                project.provider {
                    val javaCompile = project.tasks.findByName(matchingJavaName) as? JavaCompile
                    val normalized = when (val raw = javaCompile?.targetCompatibility) {
                        null, "", "1.8", "8" -> "1.8"
                        else -> raw
                    }
                    org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(normalized)
                },
            )
        }
    }
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
