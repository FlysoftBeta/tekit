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
        gradlePluginPortal()
        maven("https://maven.mozilla.org/maven2/")
    }
    versionCatalogs {
        create("okhttpLibs") {
            from(files("okhttp/gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "tekit"

include(":protocol", ":hidden-api", ":bridge", ":activation", ":daemon", ":bootstrap", ":okhttp", ":mihomo", ":rewriter", ":vpn", ":app")
include(":okhttp-idna-mapping-table")
project(":okhttp-idna-mapping-table").projectDir = file("okhttp/idna")
include(":install-fixture")
project(":install-fixture").projectDir = file("tools/emulator/install-fixture")
