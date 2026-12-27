import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.tellfit"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.tellfit"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0" // auch APP in Agent.kt
    }
    // Die Gradle-Eigenschaft tellfit.keystore nennt die Datei mit den Angaben zum Schlüssel. Fehlt sie, entsteht keine Release-APK, alles andere geht trotzdem.
    signingConfigs {
        create("tellfit") {
            val f = providers.gradleProperty("tellfit.keystore").orNull?.let { file(it) }
            if (f?.isFile == true) {
                val p = Properties().apply { f.inputStream().use { load(it) } }
                storeFile = f.resolveSibling(p.getValue("storeFile") as String)
                storePassword = p.getValue("storePassword") as String
                keyAlias = p.getValue("keyAlias") as String
                keyPassword = p.getValue("keyPassword") as String
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("tellfit")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions.unitTests {
        isIncludeAndroidResources = true
        all {
            it.systemProperty("java.io.tmpdir", it.temporaryDir.path) // Testdateien nach build/ statt in den Temp-Ordner des PCs
            it.setForkEvery(1) // Compose behält Zustand je JVM: Jede Testklasse mit Oberfläche braucht ihre eigene
        }
    }
}

// Ohne Schlüssel baute Gradle stillschweigend eine unsignierte APK
gradle.taskGraph.whenReady {
    if (android.signingConfigs.getByName("tellfit").storeFile?.isFile != true && allTasks.any { it.project == project && it.name == "packageRelease" })
        throw GradleException("Signaturschlüssel fehlt: tellfit.keystore in ~/.gradle/gradle.properties zeigt auf keine Datei")
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") // Strichcodes lesen, auf dem Handy und ohne Google-Dienste
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1") // echtes SQLite und org.json im JVM-Test
}
