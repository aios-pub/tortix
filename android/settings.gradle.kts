pluginManagement {
    repositories {
        // Mirror of Maven Central hosted by Google (same network as dl.google.com,
        // which is the most reliable endpoint from build hosts). Listed first so
        // dependency resolution survives repo.maven.apache.org hiccups.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // See the note in pluginManagement above.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        google()
        mavenCentral()
    }
}

rootProject.name = "tortix-android"
include(":app")
