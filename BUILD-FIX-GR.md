# Build fix – Kotlin 2.4.21 / Gradle 8.14.4

## 1. app/build.gradle.kts

The obsolete `android { kotlinOptions { jvmTarget = "17" } }` block was removed. Kotlin 2.4+ uses the typed compiler options DSL:

```kotlin
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// ... plugins and android configuration ...
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}
```

## 2. Gradle Wrapper

`gradle/wrapper/gradle-wrapper.properties` now uses `gradle-8.14.4-bin.zip`. This clears the old 8.9 deprecation warning reported in the user's build and is within the compatibility range for Kotlin Gradle Plugin 2.4.21.

## 3. Other versions retained

- Android Gradle Plugin: 8.7.3
- Kotlin Gradle Plugin: 2.4.21
- Nearby Connections: 19.5.1
- Java / Kotlin JVM target: 17

A real Gradle build was not executed in this environment. Run Gradle Sync and `:app:assembleDebug` in Android Studio to confirm with the installed SDK/JDK.
