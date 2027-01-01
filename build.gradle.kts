plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.4.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
    id("com.google.devtools.ksp") version "2.3.15" apply false
}

// Supply-chain security: lock all dependency versions in gradle.lockfile so
// CI and local builds resolve identical module versions. To regenerate locks:
//   ./gradlew dependencies --write-locks
// Then check in gradle.lockfile (root) and app/gradle.lockfile.
