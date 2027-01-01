/**
 * Ferry for Windows — a standalone Gradle build, deliberately NOT part of the root build.
 *
 * The root build needs the Android Gradle Plugin and the Android SDK; this one needs neither, and
 * keeping it separate means nothing here can affect the Fire TV app. Run it from the repo root:
 *
 *   ./gradlew -p windows test
 */
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        // scrcpy's own releases, fetched as plain files. build.gradle.kts checks their SHA-256.
        exclusiveContent {
            forRepository {
                ivy("https://github.com/Genymobile/scrcpy/releases/download") {
                    patternLayout { artifact("v[revision]/[module]-v[revision].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeGroup("com.genymobile.scrcpy") }
        }
    }
}

rootProject.name = "ferry-windows"
