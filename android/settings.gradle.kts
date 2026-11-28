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

rootProject.name = "tekit"

include(":protocol", ":hidden-api", ":bridge", ":activation", ":daemon", ":mitm", ":mihomo", ":vpn", ":app")
