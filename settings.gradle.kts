pluginManagement {
    repositories {
        maven(url = "https://repo.example.com/maven")
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        maven(url = "https://repo.example.com/maven")
    }
}

rootProject.name = "entangler"

include("bridge-detekt")
include("bridge-ktlint")
include("bridge-lint")
include("tools")
include("worker")
