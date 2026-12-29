import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.util.Properties

tasks.withType<Test>().configureEach {
    dependsOn(":netq:buildHostNetq")
    inputs.file(rootProject.layout.buildDirectory.file("native-host/${System.mapLibraryName("netq_jni")}"))
    jvmArgs("-Djava.library.path=${rootProject.layout.buildDirectory.dir("native-host").get().asFile.absolutePath}")
}

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

val releaseSigningFile = providers.gradleProperty("netq.signingProperties").orNull?.let(::file)
    ?: File(System.getProperty("user.home"), ".android/netq-release/signing.properties")
val releaseSigningProperties = Properties().apply {
    if (releaseSigningFile.isFile) {
        releaseSigningFile.inputStream().use { load(it) }
        require(listOf("storeFile", "storePassword", "keyAlias", "keyPassword").all {
            !getProperty(it).isNullOrBlank()
        }) { "Release signing properties must define storeFile, storePassword, keyAlias, and keyPassword" }
    }
}

kotlin {
    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    listOf(
        iosArm64(),
        iosSimulatorArm64()
    ).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
            binaryOption("bundleId", "com.sal7one.testingnetworkstuff.ComposeApp")
        }
    }

    sourceSets {
        androidMain.dependencies {
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.androidx.activity.compose)
            implementation(libs.ktor.client.okhttp)
            implementation(libs.slf4j.nop)
            implementation(libs.media3.hls)
            implementation(libs.media3.dash)
            implementation(libs.media3.ui)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        commonMain.dependencies {
            implementation(projects.netq)
            implementation(projects.nonNativeNetq)
            implementation(projects.netqStreaming)
            implementation(projects.netqKtor)
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)
            implementation(libs.ktor.client.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.ktor.client.mock)
        }
    }
}

android {
    namespace = "com.sal7one.testingnetworkstuff"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.sal7one.testingnetworkstuff"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 4
        versionName = "0.3.0"
    }
    signingConfigs {
        if (releaseSigningFile.isFile) {
            create("release") {
                val keyFile = File(releaseSigningProperties.getProperty("storeFile"))
                storeFile = if (keyFile.isAbsolute) keyFile else File(releaseSigningFile.parentFile, keyFile.path)
                storePassword = releaseSigningProperties.getProperty("storePassword")
                keyAlias = releaseSigningProperties.getProperty("keyAlias")
                keyPassword = releaseSigningProperties.getProperty("keyPassword")
            }
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    debugImplementation(libs.compose.uiTooling)
}
