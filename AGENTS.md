# EraF3 — Agent instructions

## Builds: CI only — never run ./gradlew in this sandbox

Do NOT run `./gradlew` or `gradle` locally in this workspace/sandbox. The sandbox
does not have the Android SDK, NDK, or a working Gradle distribution, and a local
build will fail. All APK builds are performed by GitHub Actions via
`.github/workflows/build-apk.yml` on push to `main` (or `workflow_dispatch`).

If you need to verify a build, push a commit to `origin main` and check the
GitHub Actions run instead of building locally.

## Repository layout

- `graal_era_android/` — Android Gradle project (AGP 8.1.1, compileSdk/targetSdk 34)
- `.github/workflows/build-apk.yml` — single CI workflow: converts `.tzst` runtime
  archives to `.tar.gz`, verifies `rootfs.tar.gz`, `dxvk.tar.gz` and
  `libbox64.so`, builds the Debug APK, uploads the artifact.
- `.gitignore` — excludes `*.apk`, `.gradle/`, `build/` (do not commit build
  artifacts or Gradle caches).

## Committed runtime assets (do not remove)

The following large assets are intentionally committed so CI can build a usable
APK without external downloads:
- `graal_era_android/app/src/main/jniLibs/arm64-v8a/libbox64.so`
- `graal_era_android/app/src/main/assets/rootfs.tzst`
- `graal_era_android/app/src/main/assets/dxwrapper/dxvk-2.4.1.tzst`
- `graal_era_android/app/src/main/assets/dxwrapper/d7vk-1.11.tzst`
- `graal_era_android/app/src/main/assets/dxwrapper/vkd3d-2.14.1.tzst`

Do not add them to `.gitignore`.
