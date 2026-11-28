# Negative Show Taps (Android 11–13)

Production-ready Kotlin & XML Android application mimicking "Show Taps" with real-time MediaProjection 1x1 pixel RGB color inversion and a battery-saving High-Contrast Mode fallback.

## Option 1: Build APK in Android Studio
1. Extract this ZIP folder.
2. Open Android Studio -> File -> Open -> select the extracted folder.
3. Wait for Gradle Sync to finish (uses compileSdk 33 / minSdk 30 / JDK 17).
4. Click Build -> Build Bundle(s) / APK(s) -> Build APK(s).
5. Locate app/build/outputs/apk/debug/app-debug.apk and install on your Android 11–13 device.

## Option 2: Build APK Automatically with GitHub Actions
1. Create a new GitHub repository and push all extracted files (including .github/workflows/build-apk.yml).
2. Open the Actions tab in your GitHub repository.
3. Click the "Build Android APK" workflow run and download "NegativeShowTaps-debug-apk".
