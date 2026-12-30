plugins {
    // :app выключен, когда ядро проверяется на Linux, поэтому Android-плагин нужен не всегда.
    if (System.getenv("RYADOM_LINUX_SDK") == null) alias(libs.plugins.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
