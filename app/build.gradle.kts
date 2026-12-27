import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

// B6: Resolve SDK path from env vars or local.properties, ignoring blank values, and verify NDK 29.
val localProps = Properties().apply {
  val lp = rootProject.file("local.properties")
  if (lp.exists()) lp.inputStream().use { load(it) }
}
val requiredNdkVersion = "29.0.13113456"
val sdkRootPath = sequenceOf(
  System.getenv("ANDROID_SDK_ROOT"),
  System.getenv("ANDROID_HOME"),
  localProps.getProperty("sdk.dir")
).firstOrNull { !it.isNullOrBlank() }?.trim() ?: ""

val hasRequiredNdk = sdkRootPath.isNotEmpty() &&
  file("$sdkRootPath/ndk/$requiredNdkVersion").let { it.isDirectory && (it.listFiles()?.isNotEmpty() == true) }
val hasCmake = sdkRootPath.isNotEmpty() &&
  file("$sdkRootPath/cmake").let { it.isDirectory && (it.listFiles()?.isNotEmpty() == true) }
val forceNativeBuild = project.findProperty("enableNativeBuild") == "true"
val hasNdkToolchain = forceNativeBuild || (hasRequiredNdk && hasCmake)
if (!hasNdkToolchain) {
  logger.warn(
    "Sky: Native NDK $requiredNdkVersion / CMake toolchain not found (sdk='$sdkRootPath'). " +
      "APK will omit native .so libraries unless -PenableNativeBuild=true or NDK $requiredNdkVersion is installed."
  )
}

android {
  namespace = "com.example"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.sky.assistant"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    ndk {
      abiFilters += listOf("arm64-v8a")
    }

    if (hasNdkToolchain) {
      externalNativeBuild {
        cmake {
          cppFlags += listOf("-std=c++17", "-O3", "-fPIC")
          arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
        }
      }
    }
  }

  if (hasNdkToolchain) {
    // llama.cpp is built with this NDK (matches upstream's Android CI; has the SVE/SME toolchain
    // support the runtime-selected CPU backends need).
    ndkVersion = requiredNdkVersion
    externalNativeBuild {
      cmake {
        path = file("src/main/cpp/CMakeLists.txt")
      }
    }
  }

  // Do not remove or modify these signingConfigs names. They are necessary for building,
  // installing, and updating Android apps in AI Studio.
  // B2: Only attach keystore/passwords when present so clean clones can still configure & build.
  val releaseKeystoreFile = file(System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks")
  val releaseStorePassword = System.getenv("STORE_PASSWORD")
  val releaseKeyPassword = System.getenv("KEY_PASSWORD")
  val hasReleaseSigning =
    releaseKeystoreFile.exists() && !releaseStorePassword.isNullOrBlank() && !releaseKeyPassword.isNullOrBlank()
  val customDebugKeystore = file("${rootDir}/debug.keystore")

  signingConfigs {
    create("release") {
      if (hasReleaseSigning) {
        storeFile = releaseKeystoreFile
        storePassword = releaseStorePassword
        keyAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "upload"
        keyPassword = releaseKeyPassword
      }
    }
    create("debugConfig") {
      if (customDebugKeystore.exists()) {
        storeFile = customDebugKeystore
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
      }
    }
  }

  val resolvedDebugSigning =
    if (customDebugKeystore.exists()) signingConfigs.getByName("debugConfig")
    else signingConfigs.getByName("debug")

  buildTypes {
    release {
      isCrunchPngs = false
      // B16: ProGuard rules are configured in proguard-rules.pro; flip isMinifyEnabled=true
      // after validating an R8 release build on a device/emulator with native libs.
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment when release signing is configured.
      if (hasReleaseSigning) {
        signingConfig = signingConfigs.getByName("release")
      }
    }
    debug {
      // Do not remove or modify this signingConfig assignment when debug.keystore is present.
      signingConfig = resolvedDebugSigning
    }
    // PERF-S7: Optimized non-debuggable test APK signed with debug key for fast Compose perf.
    create("fast") {
      initWith(getByName("release"))
      signingConfig = resolvedDebugSigning
      matchingFallbacks += "release"
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  packaging {
    jniLibs {
      // Required: ggml loads its CPU-variant backends (libggml-cpu-*.so) from nativeLibraryDir at
      // runtime, so the .so files must be extracted to disk instead of mmapped from the APK.
      useLegacyPackaging = true
    }
  }
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      isReturnDefaultValues = true
      all {
        it.systemProperty(
          "robolectric.dependency.repo.url",
          "https://maven-central.storage-download.googleapis.com/maven2"
        )
        it.systemProperty(
          "robolectric.maven.repo.url",
          "https://maven-central.storage-download.googleapis.com/maven2"
        )
      }
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
  if (hasNdkToolchain && hasRequiredNdk) {
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/ndkJniLibs"))
  }
}

if (hasNdkToolchain && hasRequiredNdk) {
  val copyNdkOpenMp = tasks.register("copyNdkOpenMp") {
    val outDir = layout.buildDirectory.dir("generated/ndkJniLibs/arm64-v8a")
    outputs.dir(outDir)
    doLast {
      val prebuiltDir = file("$sdkRootPath/ndk/$requiredNdkVersion/toolchains/llvm/prebuilt")
      val ompLib = if (prebuiltDir.isDirectory) {
        prebuiltDir.walkTopDown()
          .maxDepth(8)
          .firstOrNull {
            it.isFile &&
              it.name == "libomp.so" &&
              it.parentFile?.name == "aarch64" &&
              it.parentFile?.parentFile?.name == "linux"
          }
      } else null
      val targetDir = outDir.get().asFile
      targetDir.mkdirs()
      if (ompLib != null) {
        val dest = file("$targetDir/libomp.so")
        ompLib.copyTo(dest, overwrite = true)
        logger.lifecycle("Sky: packaged NDK OpenMP runtime from ${ompLib.absolutePath}")
      } else {
        logger.warn("Sky: libomp.so not found under ${prebuiltDir.absolutePath}; GGML_OPENMP may fail to load if linked dynamically.")
      }
    }
  }
  tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(copyNdkOpenMp)
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// B17: Ignore common secret/SDK keys so accidental .env entries are not baked into BuildConfig.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.addAll(
    listOf(
      "sdk.dir",
      "FIREBASE_APPCHECK_DEBUG_TOKEN",
      "STORE_PASSWORD",
      "KEY_PASSWORD",
      "KEYSTORE_PATH",
      "KEY_ALIAS",
      "HF_TOKEN",
      "HUGGINGFACE_TOKEN",
      "GITHUB_TOKEN",
      "DEBUG_KEYSTORE_BASE64"
    )
  )
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  // B24/VA7: Commented out unused dependencies (0 references in app/src).
  // implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  // implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}
