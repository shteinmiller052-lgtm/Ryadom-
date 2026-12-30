package app.ryadom.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Свои контурные значки, одной толщины во всём приложении. */
object Glyphs {
    private fun icon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(addPathNodes(path), stroke = SolidColor(Color.Black), strokeLineWidth = 1.7f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round).build()

    val Phone = icon("Phone", "M6 4h3l2 5-2 1.5a11 11 0 0 0 4.5 4.5L15 13l5 2v3a2 2 0 0 1-2 2A14 14 0 0 1 4 6a2 2 0 0 1 2-2z")
    val Mic = icon("Mic", "M12 15a3 3 0 0 0 3-3V7a3 3 0 0 0-6 0v5a3 3 0 0 0 3 3zM6 12a6 6 0 0 0 12 0M12 18v3")
    val Speaker = icon("Speaker", "M4 10v4h3l5 4V6L7 10zM16 9c1.5 2 1.5 4 0 6M18.5 6.5c3 3.5 3 7.5 0 11")
    val Chat = icon("Chat", "M5 5h14a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-7l-5 4v-4H5a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2z")
    val People = icon("People", "M9 12a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7zM3 19c.5-3.5 3-4.5 6-4.5s5.5 1 6 4.5M16 5.5a3.2 3.2 0 0 1 0 6M18 14.8c1.8.6 2.8 2 3 4.2")
    val PersonAdd = icon("PersonAdd", "M10 12a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7zM4 19c.5-3.5 3-4.5 6-4.5s5.5 1 6 4.5M19 8v6M16 11h6")
    val PersonRemove = icon("PersonRemove", "M10 12a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7zM4 19c.5-3.5 3-4.5 6-4.5s5.5 1 6 4.5M16 11h6")
    val At = icon("At", "M15.5 12a3.5 3.5 0 1 1-7 0 3.5 3.5 0 0 1 7 0zM15.500 8.500v5a2.500 2.500 0 0 0 5 0V12a8.500 8.500 0 1 0-3.500 6.900")
    val Block = icon("Block", "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM5.700 5.700l12.600 12.600")
    val Settings = icon("Settings", "M4 7h9M17 7h3M4 17h3M11 17h9M15 9a2 2 0 1 0 0-4 2 2 0 0 0 0 4zM9 19a2 2 0 1 0 0-4 2 2 0 0 0 0 4z")
    val Smile = icon("Smile", "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM9 9.500v.01M15 9.500v.01M8 14c1 1.700 2.400 2.500 4 2.500s3-.8 4-2.500")
    val Keyboard = icon("Keyboard", "M4 6h16a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1zM7 10v.01M12 10v.01M17 10v.01M8 14h8")
    val Erase = icon("Erase", "M9 6h11a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H9l-6-6zM11.500 9.500l5 5M16.500 9.500l-5 5")
    val Clock = icon("Clock", "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM12 7v5l3 2")
    val Send = icon("Send", "M12 19V5M6 11l6-6 6 6")
    val Back = icon("Back", "M15 5l-7 7 7 7")
    val Next = icon("Next", "M9 5l7 7-7 7")
    val Close = icon("Close", "M6 6l12 12M18 6L6 18")
    val Check = icon("Check", "M5 12.5l4.5 4.5L19 7")
    val Checks = icon("Checks", "M2 12.5l4.5 4.5L15 8M11 16l1 1 9-9")
    val Search = icon("Search", "M11 18a7 7 0 1 0 0-14 7 7 0 0 0 0 14zM20 20l-4-4")
    val Edit = icon("Edit", "M4 20l1-4L16 5l3 3L8 19zM14 7l3 3")
    val Pin = icon("Pin", "M9 4h6l-1 6 3 3H7l3-3zM12 13v7")
    val Bell = icon("Bell", "M6 16c1-2 1-4 1-7a5 5 0 0 1 10 0c0 3 0 5 1 7zM10 19a2 2 0 0 0 4 0")
    val Reply = icon("Reply", "M9 7l-5 5 5 5M4 12h9c4 0 6 2 7 6")
    val Copy = icon("Copy", "M9 8h10v12H9zM5 16V4h10")
    val Trash = icon("Trash", "M5 7h14M10 7V4h4v3M7 7l1 13h8l1-13")
    val Plus = icon("Plus", "M12 5v14M5 12h14")
    val Camera = icon("Camera", "M4 8h3l2-3h6l2 3h3a1 1 0 0 1 1 1v9a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V9a1 1 0 0 1 1-1zM12 16a3 3 0 1 0 0-6 3 3 0 0 0 0 6z")
    val Gift = icon("Gift", "M4 10h16v4H4zM6 14v6h12v-6M12 10v10M12 10c-5 0-5-5-2-5 2 0 2 3 2 5zM12 10c5 0 5-5 2-5-2 0-2 3-2 5z")
    val Qr = icon("Qr", "M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h2v2M20 14v6h-3M14 20v-1")
    val Shield = icon("Shield", "M12 3l7 3v5c0 5-3 8-7 10-4-2-7-5-7-10V6zM9 12l2 2 4-4")
    val Key = icon("Key", "M8 19a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM11 12l8-8M16 7l3 3")
    val Lock = icon("Lock", "M7 11h10a1 1 0 0 1 1 1v7a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1v-7a1 1 0 0 1 1-1zM8.5 11V8a3.5 3.5 0 0 1 7 0v3")
    val Device = icon("Device", "M8 3h8a1 1 0 0 1 1 1v16a1 1 0 0 1-1 1H8a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1zM11 18h2")
    val Brush = icon("Brush", "M12 21a9 9 0 1 1 9-9c0 3-2 4-4 4h-2c-2 0-2 2-1 3s0 2-2 2zM8 10v.01M12 7v.01M16 10v.01")
    val Image = icon("Image", "M5 5h14a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1zM4 16l5-5 4 4 2-2 5 5M15 9v.01")
    val File = icon("File", "M7 3h7l5 5v12a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1zM14 3v5h5M9 13h6M9 17h4")
    val Attach = icon("Attach", "M19 11l-7.500 7.500a4.500 4.500 0 0 1-6.400-6.400L13 4.200a3 3 0 0 1 4.300 4.300l-7.700 7.700a1.500 1.500 0 0 1-2.100-2.100L14.500 7")
    val Video = icon("Video", "M4 7h10a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V8a1 1 0 0 1 1-1zM15 11l6-3v8l-6-3z")
    val VideoOff = icon("VideoOff", "M4 7h10a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V8a1 1 0 0 1 1-1zM15 11l6-3v8l-6-3zM3 3l18 18")
    val Flip = icon("Flip", "M4 11a8 8 0 0 1 14-4l2 2M20 4v5h-5M20 13a8 8 0 0 1-14 4l-2-2M4 20v-5h5")
    val Play = icon("Play", "M8 5l11 7-11 7z")
    val Stop = icon("Stop", "M8 7h8a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H8a1 1 0 0 1-1-1V8a1 1 0 0 1 1-1z")
    val Up = icon("Up", "M5 15l7-7 7 7")
    val Down = icon("Down", "M5 9l7 7 7-7")
    val More = icon("More", "M12 6v.01M12 12v.01M12 18v.01")
    val Pause = icon("Pause", "M9 6v12M15 6v12")
    val Download = icon("Download", "M12 4v11M7 10.500l5 5 5-5M5 20h14")
    val Share = icon("Share", "M12 15V4M8 7.500L12 4l4 3.500M7 11H5v9h14v-9h-2")
    val Outgoing = icon("Outgoing", "M7 17L17 7M9 7h8v8")
    val Incoming = icon("Incoming", "M17 7L7 17M15 17H7V9")
    val HangUp = icon("HangUp", "M3 15c0-2 .5-3 1.5-3.8C6.500 9.700 9 9 12 9s5.500.7 7.500 2.200c1 .8 1.500 1.800 1.500 3.800a1 1 0 0 1-1.200 1l-3.300-.7a1 1 0 0 1-.8-1v-1.800a11 11 0 0 0-7.400 0v1.800a1 1 0 0 1-.8 1L4.200 16A1 1 0 0 1 3 15z")
    val MicOff = icon("MicOff", "M12 15a3 3 0 0 0 3-3V7a3 3 0 0 0-6 0v5a3 3 0 0 0 3 3zM6 12a6 6 0 0 0 12 0M12 18v3M4 4l16 16")
    val Warning = icon("Warning", "M12 4l9 16H3zM12 10v4M12 17v.01")
    val Exit = icon("Exit", "M10 4H5a1 1 0 0 0-1 1v14a1 1 0 0 0 1 1h5M15 8l4 4-4 4M19 12H9")
}
