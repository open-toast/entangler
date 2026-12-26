dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven(url = "https://repo.example.com/maven")
    }
}

rootProject.name = "entangler"

include("bridge-detekt")
include("bridge-lint")
include("bridge-protocol")
include("bridge-spotless")
include("harness-api")
include("harness-claude")
include("harness-codex")
include("sync")
include("tools")
include("worker")
