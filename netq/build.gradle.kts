import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import java.util.Properties

plugins {
  alias(libs.plugins.kotlinMultiplatform)
  alias(libs.plugins.androidLibrary)
}

val sdkDirectory = Properties().apply {
  rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}.getProperty("sdk.dir")
val cmakeExecutable = providers.gradleProperty("netq.cmakeExecutable")
  .orElse(sdkDirectory?.let { "$it/cmake/3.22.1/bin/cmake" } ?: "cmake")
val nativeSource = rootProject.file("native")
val hostBuild = rootProject.layout.buildDirectory.dir("native-host")
val configureHostNetq = tasks.register<Exec>("configureHostNetq") {
  inputs.file(nativeSource.resolve("CMakeLists.txt"))
  inputs.property("javaHome", System.getProperty("java.home"))
  environment("JAVA_HOME", System.getProperty("java.home"))
  outputs.file(hostBuild.map { it.file("CMakeCache.txt") })
  commandLine(cmakeExecutable.get(), "-S", nativeSource, "-B", hostBuild.get().asFile,
    "-DNETQ_BUILD_JNI=ON", "-DNETQ_BUILD_TESTS=ON", "-DCMAKE_BUILD_TYPE=Debug")
}
val buildHostNetq = tasks.register<Exec>("buildHostNetq") {
  dependsOn(configureHostNetq)
  inputs.file(nativeSource.resolve("CMakeLists.txt"))
  inputs.file(hostBuild.map { it.file("CMakeCache.txt") })
  inputs.dir(nativeSource.resolve("src"))
  inputs.dir(nativeSource.resolve("include"))
  inputs.dir(nativeSource.resolve("tests"))
  inputs.file(file("src/androidMain/cpp/netq_jni.cpp"))
  outputs.file(hostBuild.map { it.file(System.mapLibraryName("netq_jni")) })
  outputs.file(hostBuild.map { it.file("netq-tests") })
  commandLine(cmakeExecutable.get(), "--build", hostBuild.get().asFile, "--parallel", "4")
}
tasks.withType<Test>().configureEach {
  dependsOn(buildHostNetq)
  inputs.file(hostBuild.map { it.file(System.mapLibraryName("netq_jni")) })
  jvmArgs("-Djava.library.path=${hostBuild.get().asFile.absolutePath}")
}

kotlin {
  androidTarget {
    compilerOptions {
      jvmTarget.set(JvmTarget.JVM_11)
    }
  }

  iosX64()
  iosArm64()
  iosSimulatorArm64()

  sourceSets {
    val commonMain by getting {
      dependencies {
        api(libs.kotlinx.coroutines.core)
        api(project(":netq-observer"))
      }
    }
    val commonTest by getting {
      dependencies {
        implementation(kotlin("test"))
      }
    }
    androidInstrumentedTest.dependencies {
      implementation(libs.androidx.testExt.junit)
      implementation(libs.androidx.test.runner)
    }

  }

  // iOS cinterop
  targets.withType<KotlinNativeTarget>().configureEach {
    val targetName = name
    val architecture = if (targetName == "iosX64") "x86_64" else "arm64"
    val sdk = if (targetName == "iosArm64") "iphoneos" else "iphonesimulator"
    val archiveDirectory = layout.buildDirectory.dir("native/$targetName")
    val suffix = targetName.replaceFirstChar { it.uppercaseChar() }
    val configureCore = tasks.register<Exec>("configureNetq$suffix") {
      inputs.file(nativeSource.resolve("CMakeLists.txt"))
      inputs.property("architecture", architecture)
      inputs.property("sdk", sdk)
      outputs.file(archiveDirectory.map { it.file("CMakeCache.txt") })
      commandLine(cmakeExecutable.get(), "-S", nativeSource, "-B", archiveDirectory.get().asFile,
        "-DCMAKE_SYSTEM_NAME=iOS", "-DCMAKE_OSX_SYSROOT=$sdk", "-DCMAKE_OSX_ARCHITECTURES=$architecture",
        "-DCMAKE_OSX_DEPLOYMENT_TARGET=15.0", "-DNETQ_BUILD_SHARED=OFF", "-DCMAKE_BUILD_TYPE=Release")
    }
    val buildCore = tasks.register<Exec>("buildNetq$suffix") {
      dependsOn(configureCore)
      inputs.file(nativeSource.resolve("CMakeLists.txt"))
      inputs.file(archiveDirectory.map { it.file("CMakeCache.txt") })
      inputs.dir(nativeSource.resolve("src"))
      inputs.dir(nativeSource.resolve("include"))
      outputs.file(archiveDirectory.map { it.file("libnetq-core.a") })
      commandLine(cmakeExecutable.get(), "--build", archiveDirectory.get().asFile,
        "--target", "netq-core", "--parallel", "4")
    }
    compilations.getByName("main") {
      cinterops.create("netq") {
        defFile(project.file("src/nativeInterop/cinterop/netq.def"))
        includeDirs(nativeSource.resolve("include"))
        extraOpts("-libraryPath", archiveDirectory.get().asFile.absolutePath)
        tasks.named(interopProcessingTaskName).configure {
          dependsOn(buildCore)
          inputs.dir(nativeSource.resolve("include"))
          inputs.file(archiveDirectory.map { it.file("libnetq-core.a") })
        }
      }
    }
  }
}

android {
  namespace = "com.yourorg.netq"
  compileSdk = libs.versions.android.compileSdk.get().toInt()

  defaultConfig {
    minSdk = 23
    targetSdk = libs.versions.android.targetSdk.get().toInt()
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    consumerProguardFiles("consumer-rules.pro")

    externalNativeBuild {
      cmake {
        cppFlags += "-std=c++17"
      }
    }
  }

  externalNativeBuild {
    cmake {
      path = file("src/androidMain/cpp/CMakeLists.txt")
      version = "3.22.1"
    }
  }

  packaging {
    jniLibs {
      useLegacyPackaging = false
    }
  }
}
