dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
}

rootProject.name = "entangler"

include("analyzer-api")
include("analyzer-buf")
include("analyzer-detekt")
include("analyzer-detekt:tool")
include("analyzer-lint")
include("analyzer-lint:tool")
include("analyzer-spotless")
include("analyzer-spotless:tool")
include("bench")
include("evals")
include("harness-api")
include("harness-claude")
include("harness-codex")
include("regression")
include("sync")
include("worker")
include("worker-client")
