plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The proroot runtime binaries live at the repository root (arm64-v8a/*.so) and
// are the single source of truth (kept in sync with upstream). They are staged
// into the build directory in the layout AGP expects: <root>/<abi>/*.so
val prorootJni = layout.buildDirectory.dir("generated/prorootJni")
val stageProrootLibs = tasks.register<Copy>("stageProrootLibs") {
    from(rootProject.file("../arm64-v8a")) {
        include("*.so")
    }
    into(prorootJni.map { it.dir("arm64-v8a") })
}

android {
    namespace = "io.proroom.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.proroom.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        resourceConfigurations += listOf("en", "zh")
    }

    // Packaged verbatim so the launcher can exec them and discover its sibling
    // components via /proc/self/exe.
    sourceSets.getByName("main") {
        jniLibs.srcDir(prorootJni)
        assets.srcDir(file("src/main/assets"))
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
        }
        getByName("release") {
            // Signed with the standard debug keystore so sideloaded builds can be
            // installed without extra secrets. Replace with your own keystore for
            // production distribution.
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // Required: the launcher (.so) must be extracted to nativeLibraryDir
            // with the executable bit set, otherwise ProcessBuilder cannot start it.
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "META-INF/*.kotlin_module",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*"
            )
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("org.apache.commons:commons-compress:1.26.2")
}

// AGP does not infer the dependency on our staging task from a Provider srcDir,
// so wire it explicitly for every JNI merging task.
tasks.matching { it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(stageProrootLibs)
}
