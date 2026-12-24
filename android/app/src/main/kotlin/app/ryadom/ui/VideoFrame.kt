package app.ryadom.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

/** Картинка с камеры. Вертикальная заполняет место целиком, горизонтальная видна вся. */
@Composable
fun VideoPicture(track: VideoTrack, egl: EglBase.Context, isMirrored: Boolean, modifier: Modifier = Modifier, fills: Boolean = false) = key(track) {
    var ratio by remember { mutableFloatStateOf(0f) }
    Box(modifier, Alignment.Center) {
        AndroidView({ VideoTexture(it, egl) { size -> ratio = size }.apply { show(track) } }, if (ratio > 1f && !fills) Modifier.aspectRatio(ratio) else Modifier.fillMaxSize(),
            onRelease = VideoTexture::release) { it.setMirror(isMirrored) }
    }
}

/** В отличие от SurfaceView её можно скруглять, двигать и класть под другие элементы. */
private class VideoTexture(context: Context, egl: EglBase.Context, private val onRatio: (Float) -> Unit) : TextureView(context), TextureView.SurfaceTextureListener, VideoSink {
    private val renderer = EglRenderer("video").apply { init(egl, EglBase.CONFIG_PLAIN, GlRectDrawer()) }
    private var track: VideoTrack? = null
    @Volatile private var ratio = 0f

    init { surfaceTextureListener = this; isOpaque = false }

    fun show(track: VideoTrack) { this.track = track; track.addSink(this) }
    fun setMirror(on: Boolean) = renderer.setMirror(on)

    fun release() {
        runCatching { track?.removeSink(this) } // звонок мог закончиться раньше экрана
        track = null
        renderer.release()
    }

    override fun onFrame(frame: VideoFrame) {
        val now = frame.rotatedWidth.toFloat() / frame.rotatedHeight
        if (now != ratio) { ratio = now; post { onRatio(now) } }
        renderer.onFrame(frame)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (bottom > top) renderer.setLayoutAspectRatio((right - left).toFloat() / (bottom - top))
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = renderer.createEglSurface(surface)
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        // Рисующий поток должен отпустить поверхность до того, как система её уничтожит.
        val done = java.util.concurrent.CountDownLatch(1)
        renderer.releaseEglSurface(done::countDown)
        done.await(1, java.util.concurrent.TimeUnit.SECONDS)
        return true
    }
}
