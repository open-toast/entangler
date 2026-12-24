pluginManagement {
    repositories {
        maven(url = "https://repo.example.com/maven")
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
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
