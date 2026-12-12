pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // 本机 repo.maven.apache.org 解析超时；repo1 能连但只有 ~250KB/s（大 jar 必超时），
        // aliyun 镜像秒下，故排在 Central 系最前。三者都是同一份 Maven Central。
        maven("https://maven.aliyun.com/repository/public")
        maven("https://repo1.maven.org/maven2/")
        mavenCentral()
    }
}

rootProject.name = "PVZ2LevelEditor"
include(":app")
 