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
        mavenCentral()
    }
}
rootProject.name = "Ryadom"
include(":core")
// Папка с Matrix SDK под Linux (tools/linux-sdk.sh) включает сквозную проверку без телефона и Android SDK.
if (System.getenv("RYADOM_LINUX_SDK") != null) include(":e2e") else include(":app")
