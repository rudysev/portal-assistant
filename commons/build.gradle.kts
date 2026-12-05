import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlin.jvm)
  // Android Lint on a pure-JVM module, so :commons gets the same gate as :commons-android.
  alias(libs.plugins.android.lint)
  alias(libs.plugins.dependency.analysis) // `buildHealth` advice; see the root build
  alias(libs.plugins.kotlinter)
  alias(libs.plugins.detekt)
}

// Target Java 11 bytecode so :app (AGP compileOptions 11) can consume it,
// regardless of the JDK that runs the build. No toolchain download required.
java {
  sourceCompatibility = JavaVersion.VERSION_11
  targetCompatibility = JavaVersion.VERSION_11
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_11) } }

dependencies {
  testImplementation(libs.junit)
}

tasks.test {
  useJUnit()
  testLogging { events("passed", "skipped", "failed") }
}
