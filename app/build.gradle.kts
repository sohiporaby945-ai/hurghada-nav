plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hurghadanav.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hurghadanav.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 10
        versionName = "2.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    androidResources {
        noCompress += "bin"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

tasks.register("ensureHurghadaMap") {
    doLast {
        val mapFile = file("src/main/assets/hurghada_map.bin")
        if (!mapFile.exists() || mapFile.length() < 50_000L) {
            val scriptFile = rootProject.file("scripts/fetch_hurghada_map.py")
            if (!scriptFile.exists()) {
                throw org.gradle.api.GradleException("Missing scripts/fetch_hurghada_map.py")
            }
            println("Fetching Hurghada offline map automatically via fetch_hurghada_map.py...")
            val proc = ProcessBuilder("python3", scriptFile.absolutePath)
                .directory(rootProject.projectDir)
                .inheritIO()
                .start()
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                throw org.gradle.api.GradleException("fetch_hurghada_map.py failed with exit code $exitCode")
            }
        }
        if (!mapFile.exists() || mapFile.length() < 50_000L) {
            throw org.gradle.api.GradleException("Offline map asset app/src/main/assets/hurghada_map.bin was not generated!")
        }
        println("Verified Hurghada offline map asset: ${mapFile.length() / 1024} KB")
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn("ensureHurghadaMap")
}
