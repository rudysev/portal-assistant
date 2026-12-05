plugins {
  alias(libs.plugins.android.application) apply false
  // :commons-android (the Android capture/wake shells) and Android Lint on the pure-JVM :commons.
  alias(libs.plugins.android.library) apply false
  alias(libs.plugins.android.lint) apply false
  // The pure-JVM :commons module. Same `kotlin` version as kotlin.android below.
  alias(libs.plugins.kotlin.jvm) apply false
  // Only puts KGP `libs.versions.kotlin` on the build classpath, overriding the older KGP that AGP's built-in Kotlin
  // depends on. Never applied: AGP 9 registers the Kotlin support itself.
  alias(libs.plugins.kotlin.android) apply false
  alias(libs.plugins.kotlin.compose) apply false
  // ktlint via kotlinter (ADR 0001), applied here for the Gradle-script lint below.
  alias(libs.plugins.kotlinter)
  alias(libs.plugins.detekt) apply false
  // Dependency advice (`./gradlew buildHealth`), run as its own CI job and not part of `check`. :app applies it too
  // (no auto-apply from the root).
  alias(libs.plugins.dependency.analysis)
  base
}

// kotlinter's lintKotlin only covers source sets, so lint the Gradle scripts here (the pre-commit hook does too).
val lintKotlinScripts = tasks.register<org.jmailen.gradle.kotlinter.tasks.LintTask>("lintKotlinScripts") {
  source(fileTree(rootDir) { include("*.gradle.kts", "*/*.gradle.kts") })
}
tasks.check { dependsOn(lintKotlinScripts) }
val formatKotlinScripts = tasks.register<org.jmailen.gradle.kotlinter.tasks.FormatTask>("formatKotlinScripts") {
  source(fileTree(rootDir) { include("*.gradle.kts", "*/*.gradle.kts") })
}
// The root has no formatKotlin of its own, so `./gradlew formatKotlin` also fixes the Gradle scripts.
tasks.register("formatKotlin") { dependsOn(formatKotlinScripts) }

dependencyAnalysis {
  issues {
    all {
      onAny { severity("fail") }
    }
  }
}

// One copy of the quality gates for :app and every module: Kotlin compiler, Android Lint and detekt settings live
// here, keyed on the plugins each project applies, so a module only lists its plugins. ktlint (kotlinter) needs no
// block: its only config is the root `.editorconfig`. Warnings are errors everywhere and there are no baselines.
subprojects {
  // Keep the build warning-free: any compiler warning fails compilation.
  tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    compilerOptions.allWarningsAsErrors.set(true)
  }

  // Any lint warning fails the build. No baseline: suppress inline only, with a reason.
  fun com.android.build.api.dsl.Lint.gate() {
    warningsAsErrors = true
    abortOnError = true
    checkReleaseBuilds = true
    // Dependency-freshness checks query Maven/Google at lint time, so the result changes whenever upstream ships a
    // release, not when this code changes. Dependency updates are deliberate (Renovate/Dependabot are out of scope).
    disable += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable")
  }
  // Android Lint on a pure-JVM module (the standalone lint plugin).
  pluginManager.withPlugin("com.android.lint") { extensions.configure<com.android.build.api.dsl.Lint> { gate() } }
  listOf("com.android.application", "com.android.library").forEach { id ->
    pluginManager.withPlugin(id) {
      extensions.configure<com.android.build.api.dsl.CommonExtension>("android") { lint.gate() }
      // `check` lints only the default (debug) variant. Lint release too, so release-variant problems fail pre-push
      // and CI rather than waiting for lintVital, which only runs on assembleRelease and nothing builds that.
      tasks.named("check") { dependsOn("lintRelease") }
    }
  }

  pluginManager.withPlugin("dev.detekt") {
    // detekt's defaults plus the opt-ins in the one config/detekt/detekt.yml (the pre-commit hook reads it too).
    extensions.configure<dev.detekt.gradle.extensions.DetektExtension> {
      buildUponDefaultConfig.set(true)
      config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    }
    // `check` runs the type-resolving tasks (detektMain/detektTest: main and test classes, every variant) instead of
    // the plugin's default `detekt` task, which analyses the same sources without type resolution. `detekt` is
    // disabled rather than unhooked from `check`, so this holds however the plugin wires it.
    tasks.named("detekt") { enabled = false }
    tasks.named("check") { dependsOn("detektMain", "detektTest") }
    // Android variants: the plugin's detekt classpath (the Kotlin compile classpath) lacks BuildConfig, which javac
    // compiles, so type resolution reports it unresolved ("compiler errors found during analysis"). The plugin sets
    // the classpath only as a convention, which any from() discards, so restate it in full: Kotlin libraries plus the
    // variant's javac classes. `libraries` goes in as the FileCollection itself, not via kotlinc.map {} as the
    // plugin's convention does: the Provider drops the build dependencies of its artifact transforms, which Gradle
    // deprecates ("undeclared_artifact_transform_input").
    pluginManager.withPlugin("com.android.base") {
      listOf("Debug", "Release", "DebugUnitTest").forEach { variant ->
        tasks.matching { it.name == "detekt$variant" }.configureEach {
          val kotlinc = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compile${variant}Kotlin")
          val javac = tasks.named<JavaCompile>("compile${variant}JavaWithJavac")
          (this as dev.detekt.gradle.Detekt).classpath.setFrom(
            kotlinc.get().libraries,
            javac.flatMap { it.destinationDirectory },
          )
        }
      }
    }
  }
}
