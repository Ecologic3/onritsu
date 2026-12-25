pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Onritsu"
include(":app", ":source")

// A folder with a module that finds new songs on the phone, see "Song sources" in docs/ARCHITECTURE.md.
providers.gradleProperty("ONRITSU_SONG_SOURCE").orNull?.let {
    include(":song-source")
    project(":song-source").projectDir = file(it)
}
