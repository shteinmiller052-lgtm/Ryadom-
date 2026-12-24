package org.matrix.rustsdk

import android.content.Context

/**
 * Имя пакета и класса задано библиотекой Matrix: она ищет этот метод сама.
 * Без него библиотека не может проверить сертификат сервера, и любой запрос по HTTPS падает.
 */
object Android {
    init { System.loadLibrary("matrix_sdk_ffi") }

    @JvmStatic
    external fun init(context: Context)
}
