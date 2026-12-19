pluginManagement { repositories { maven { url = uri("file:///home/hatch/workspace/tools/local-maven") }; google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { maven { url = uri("file:///home/hatch/workspace/tools/local-maven") }; mavenCentral(); google() }
}
rootProject.name = "Joyride"
include(":app")
