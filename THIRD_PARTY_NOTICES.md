# Third-party notices

This file records the principal third-party components identified in the repository. It is not yet a complete SBOM of every transitive dependency; the exact resolved dependency graph must be regenerated for each release.

## rclone

- Project: [rclone](https://github.com/rclone/rclone)
- Version: `v1.76.1`
- Use: compiled from the official source into `librclone.aar` and included in the Android application.
- License: MIT. The upstream copyright and license text are preserved in [LICENSES/rclone-MIT.txt](LICENSES/rclone-MIT.txt).
- Local adaptation: `native/rclone-android/patches/kiwasync_env.go` adds a narrowly scoped environment-variable bridge for gomobile; the build script applies it to the fetched upstream source.

## Android and Kotlin ecosystem

The application uses AndroidX/Jetpack, Kotlin, Kotlin coroutines and related Android build tooling. Their components are distributed under their respective upstream terms, commonly Apache License 2.0. A copy of Apache License 2.0 is included at [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt).

The declared versions and direct dependency coordinates are maintained in `gradle/libs.versions.toml` and `app/build.gradle.kts`. This notice does not claim to enumerate every transitive artifact.

## Release compliance checklist

Before distributing an APK/AAR, regenerate and review the complete resolved Gradle dependency report and the rclone Go module dependency/license inventory. Include all required copyright notices and license texts for the exact artifacts shipped. Do not treat this introductory notice as a substitute for that release-by-release review.
