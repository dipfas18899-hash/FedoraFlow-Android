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

rootProject.name = "FedoraFlow-Android"

include(
    ":app",
    ":core:model",
    ":core:profiler",
    ":core:runtime",
    ":core:display",
    ":core:bridges",
    ":lorie",
    ":shell-loader:stub"
)
