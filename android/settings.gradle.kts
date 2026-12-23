pluginManagement {
    repositories {
        google { content { includeGroupByRegex("androidx.*"); includeGroupByRegex("com\\.android.*"); includeGroupByRegex("com\\.google\\.(android|testing).*") } }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google { content { includeGroupByRegex("androidx.*"); includeGroupByRegex("com\\.android.*"); includeGroupByRegex("com\\.google\\.(android|testing).*") } }
        // Проверка сертификатов для Matrix SDK. Авторы раздают её только отсюда.
        exclusiveContent {
            forRepository { maven("https://raw.githubusercontent.com/rustls/rustls-platform-verifier/maven-archive/android-release-support/maven/") }
            filter { includeGroup("org.rustls") }
        }
        mavenCentral()
    }
}
rootProject.name = "Ryadom"
include(":core")
// Папка с Matrix SDK под Linux (tools/linux-sdk.sh) включает сквозную проверку без телефона и Android SDK.
if (System.getenv("RYADOM_LINUX_SDK") != null) include(":e2e") else include(":app")
