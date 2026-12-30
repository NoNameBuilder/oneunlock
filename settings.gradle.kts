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
        val ghUser = System.getenv("GH_USERNAME").orEmpty()
        val ghToken = System.getenv("GH_ACCESS_TOKEN").orEmpty()
        fun githubPackages(ownerRepo: String) {
            maven {
                name = "GitHubPackages-${ownerRepo.replace('/', '-')}"
                url = uri("https://maven.pkg.github.com/$ownerRepo")
                credentials {
                    username = ghUser
                    password = ghToken
                }
                content {
                    includeGroupByRegex("sesl\\..*")
                    includeGroup("io.github.tribalfs")
                }
            }
        }
        githubPackages("tribalfs/oneui-design")
        githubPackages("tribalfs/sesl-androidx")
        githubPackages("tribalfs/sesl-material-components-android")
    }
}

rootProject.name = "OneUnlock"
include(":app")
