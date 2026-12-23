// Сквозная проверка ядра на настоящем сервере без телефона: тот же код, что в приложении,
// та же версия Matrix SDK, но собранная под Linux (см. tools/linux-sdk.sh).
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}
val sdk = file(System.getenv("RYADOM_LINUX_SDK"))
kotlin { sourceSets.main { kotlin.srcDir("../app/src/main/kotlin/app/ryadom/matrix") } }
dependencies {
    implementation(project(":core"))
    implementation(files(sdk.resolve("classes.jar")))
    implementation(libs.jna)
}
application {
    mainClass = "app.ryadom.e2e.MainKt"
    applicationDefaultJvmArgs = listOf("-Djna.library.path=$sdk")
}
