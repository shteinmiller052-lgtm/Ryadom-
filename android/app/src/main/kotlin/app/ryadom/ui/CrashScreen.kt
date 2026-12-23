package app.ryadom.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Показывается после сбоя вместо переписки и устроен как можно проще, чтобы открыться, что бы ни сломалось. */
@Composable
fun CrashScreen(report: String, onOpen: () -> Unit) = Backdrop {
    val context = LocalContext.current
    var isCopied by remember { mutableStateOf(false) }
    Column(Modifier.align(Alignment.TopCenter).systemBarsPadding().column().fillMaxHeight().padding(20.dp), Arrangement.spacedBy(12.dp)) {
        Title("Приложение закрылось из-за ошибки")
        Text("Переписка и вход на месте. Отправьте отчёт разработчику: в нём только описание ошибки и модель телефона, без сообщений и имён.")
        BigButton("Отправить отчёт", icon = Glyphs.Share) {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report), null))
        }
        BigButton(if (isCopied) "Скопировано" else "Скопировать", icon = Glyphs.Copy, quiet = true) {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Отчёт", report))
            isCopied = true
        }
        BigButton("Открыть «Рядом»", quiet = true, onClick = onOpen)
        Column(Modifier.weight(1f).fillMaxWidth().card().verticalScroll(rememberScrollState()).padding(12.dp)) {
            Text(report, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, color = Theme.colors.secondary)
        }
    }
}
