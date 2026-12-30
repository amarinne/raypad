import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.PrivateKey
import java.util.Locale
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.ez.flipperremote"
    compileSdk = 37

    val keystorePath = providers.environmentVariable("SIGNING_KEYSTORE_FILE").orNull
    val releaseStorePassword = providers.environmentVariable("SIGNING_STORE_PASSWORD").orNull
    val releaseKeyAlias = providers.environmentVariable("SIGNING_KEY_ALIAS").orNull
    val releaseKeyPassword = providers.environmentVariable("SIGNING_KEY_PASSWORD").orNull
    var releaseKeystoreValid = false
    var releaseSigningError = "release signing credentials are missing"
    if (!keystorePath.isNullOrBlank() &&
        !releaseStorePassword.isNullOrEmpty() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrEmpty() &&
        file(keystorePath).isFile
    ) {
        try {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType())
            file(keystorePath).inputStream().use { ks.load(it, releaseStorePassword.toCharArray()) }
            val key = ks.getKey(releaseKeyAlias, releaseKeyPassword.toCharArray())
            if (key !is PrivateKey || ks.getCertificate(releaseKeyAlias) == null) {
                throw KeyStoreException("alias does not contain a private key and certificate")
            }
            releaseKeystoreValid = true
            releaseSigningError = ""
        } catch (t: Throwable) {
            releaseSigningError = "release signing credentials are unusable (${t.javaClass.simpleName})"
        }
    }

    val releaseSigningValid = releaseKeystoreValid
    val releaseSigningErrorMsg = releaseSigningError
    tasks.matching { task ->
        task.name.lowercase(Locale.ROOT).matches(Regex("(assemble|package|bundle).*release.*")) ||
            task.name == "preReleaseBuild"
    }.configureEach {
        doFirst {
            if (!releaseSigningValid) {
                throw GradleException("RayPad: $releaseSigningErrorMsg; refusing to create release artifacts.")
            }
        }
    }

    defaultConfig {
        applicationId = "com.ez.raypad"
        minSdk = 26
        targetSdk = 35
        versionCode = 104
        versionName = "1.0.4"
    }

    signingConfigs {
        if (releaseKeystoreValid) {
            create("release") {
                storeFile = file(keystorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    androidResources {
        localeFilters += listOf("en")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            vcsInfo {
                include = false
            }
            if (releaseKeystoreValid) {
                signingConfig = signingConfigs.getByName("release")
            }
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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/*.version",
                "/META-INF/androidx/**/LICENSE.txt",
                "/META-INF/org/jetbrains/kotlinx/**/verification.properties",
                "/kotlin/**/*.kotlin_builtins",
                "/DebugProbesKt.bin",
            )
        }
    }
}

androidComponents {
    // There is no androidTest source set, but lint still analyzes the empty component on every gate run.
    beforeVariants { it.androidTest.enable = false }
}

composeCompiler {
    if (providers.gradleProperty("composeCompilerReports").orNull == "true") {
        reportsDestination = layout.buildDirectory.dir("compose_compiler")
        metricsDestination = layout.buildDirectory.dir("compose_compiler")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")

    implementation("androidx.compose.ui:ui:1.8.3")
    implementation("androidx.compose.foundation:foundation:1.8.3")
    implementation("androidx.compose.material3:material3:1.4.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    testImplementation("junit:junit:4.13.2")
}

val runPerfBenchProp = providers.systemProperty("runPerfBench").orElse("false").get()
tasks.withType<Test>().configureEach {
    systemProperty("runPerfBench", runPerfBenchProp)
    if (runPerfBenchProp == "true") {
        testLogging {
            showStandardStreams = true
        }
    }
}

abstract class VerifyReleaseApkAssetsTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val releaseApk: RegularFileProperty

    @TaskAction
    fun verify() {
        val apk = releaseApk.get().asFile
        if (!apk.isFile) {
            throw GradleException("Expected release APK at ${apk.absolutePath}")
        }
        ZipFile(apk).use { zip ->
            val entry = zip.getEntry("assets/irdb-index.json")
                ?: throw GradleException("Release APK is missing assets/irdb-index.json")
            if (entry.size <= 1_000_000L) {
                throw GradleException("Release APK assets/irdb-index.json looks truncated (${entry.size} bytes)")
            }
        }
    }
}

val verifyReleaseApkAssets = tasks.register<VerifyReleaseApkAssetsTask>("verifyReleaseApkAssets") {
    group = "verification"
    description = "Verifies assets/irdb-index.json is packaged inside the release APK."
    releaseApk.set(layout.buildDirectory.file("outputs/apk/release/app-release.apk"))
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(verifyReleaseApkAssets)
}
