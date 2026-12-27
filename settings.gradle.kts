dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
}

rootProject.name = "entangler"

include("bench")
include("bridge-detekt")
include("bridge-lint")
include("bridge-protocol")
include("bridge-spotless")
include("client")
include("evals")
include("harness-api")
include("harness-claude")
include("harness-codex")
include("regression")
include("sync")
include("tools")
include("worker")
include("worker-client")
