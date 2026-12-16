import java.nio.charset.StandardCharsets
import java.util.Properties
import org.gradle.api.GradleException
import org.gradle.api.tasks.bundling.Zip

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val versionPropsFile = rootProject.file("../version.properties")
val versionProps = Properties().apply {
    if (versionPropsFile.exists()) {
        versionPropsFile.reader(StandardCharsets.UTF_8).use { load(it) }
    }
}
val linkVersionName = versionProps.getProperty("VERSION_NAME", "2.0.0").trim()
val linkVersionDisplay = versionProps.getProperty("VERSION_DISPLAY", "2.0 Nadi").trim()
val linkVersionCode = versionProps.getProperty("VERSION_CODE", "200").trim().toIntOrNull() ?: 200

val ossNoticesDir = project.file("build/generated/oss_notices")
ossNoticesDir.mkdirs()
val rootLicense = rootProject.file("../LICENSE")
if (rootLicense.exists()) {
    val dst = File(ossNoticesDir, "LICENSE.txt")
    val srcText = rootLicense.readText(StandardCharsets.UTF_8)
    if (!dst.exists() || dst.readText(StandardCharsets.UTF_8) != srcText) {
        dst.writeText(srcText, StandardCharsets.UTF_8)
    }
}

android {
    namespace = "org.nadios.link"
    compileSdk {
        version = release(37)
    }

    sourceSets {
        getByName("main").assets.srcDir(ossNoticesDir)
    }

    defaultConfig {
        applicationId = "org.nadios.link"
        minSdk = 31
        targetSdk = 36
        versionCode = linkVersionCode
        versionName = linkVersionName
        buildConfigField("String", "VERSION_DISPLAY", "\"$linkVersionDisplay\"")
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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
    implementation(libs.libxposed.service)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}

tasks.register<Zip>("packageKsuModule") {
    dependsOn("assembleDebug")
    val ksuDir = rootProject.file("../ksu-module")
    val outDir = File(ksuDir, "dist")
    val apkFile = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")

    archiveFileName.set("NadiLink-KSU-v${linkVersionName}.zip")
    destinationDirectory.set(outDir)

    from(ksuDir) {
        exclude("dist/**")
        filesMatching("*.sh") {
            permissions {
                unix("0755")
            }
        }
    }
    from(apkFile) {
        into("system/priv-app/NadiLink")
        rename { "NadiLink.apk" }
    }

    doFirst {
        val builtApk = apkFile.get().asFile
        if (!builtApk.isFile) {
            throw GradleException("Missing built APK for KSU packaging: ${builtApk.absolutePath}")
        }
        outDir.mkdirs()
    }
}
