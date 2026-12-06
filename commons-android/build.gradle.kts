import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  // AGP 9 has built-in Kotlin support (the apps likewise apply no standalone kotlin-android plugin).
  alias(libs.plugins.android.library)
  alias(libs.plugins.dependency.analysis) // `buildHealth` advice; see the root build
  alias(libs.plugins.kotlinter)
  alias(libs.plugins.detekt)
}

// Android-coupled capture and wake helpers (the bits that can't live in the pure-JVM :commons), used by :app.

android {
  namespace = "com.portal.commons.audio"
  compileSdk = 36

  defaultConfig {
    minSdk = 28 // Android 9 — Portal+ ("aloha"), matches :app
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }

  testOptions {
    // Use the bundled org.json (testRuntimeOnly) instead of android.jar's throwing stubs, so the
    // wake decoder's JSON parsing can be exercised in plain JVM unit tests.
    unitTests.isReturnDefaultValues = true
  }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_11) } }

dependencies {
  // PcmDevice seam + PcmCaptureFormat. `api`: they appear in this module's public signatures.
  api(project(":commons"))
  // On-device wake-word recognition (WakeDetector/WakeMicEngine) — free, keyless, offline, no GMS.
  implementation(libs.vosk.android)
  testImplementation(libs.junit)
  // Real org.json for the WakeDetector tests: main code calls it, the tests never reference it, so it is
  // only needed on the test runtime classpath (in place of android.jar's throwing stubs).
  testRuntimeOnly(libs.json)
}
