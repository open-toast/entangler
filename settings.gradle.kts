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
include("bridge-lint")
include("bridge-spotless")
include("tools")
include("worker")
