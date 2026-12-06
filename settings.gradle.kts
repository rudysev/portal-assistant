pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
        includeGroupByRegex("androidx.*")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
}

plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    mavenCentral()
  }
}

rootProject.name = "Portal Assistant"

include(":app")
// Capture and wake code imported from portal-commons (git subtree, history kept). Package names unchanged.
include(":commons") // pure JVM: DebugLog, PcmLevel, PcmCapture, WakeMatcher
include(":commons-android") // Android shells: AudioRecordPcmDevice, WakeDetector, WakeMicEngine (Vosk)
