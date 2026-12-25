dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                flatDir {
                }
            }
            filter {
            }
        }
        maven(url = "https://repo.example.com/maven")
    }
}

rootProject.name = "entangler"

include("bridge-detekt")
include("bridge-lint")
include("bridge-spotless")
include("tools")
include("worker")
