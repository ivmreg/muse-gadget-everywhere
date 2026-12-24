package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** A screen of this app that shows what Muse asked for. screen.clear and the end of the service close that, which need not be the screen. */
interface MuseScreen { fun closeMuseScreen() }

/**
 * Muse's card: title, text, picture, buttons and Close. Main thread. It is only a view: the window, the
 * Back key and the screen staying on belong to whoever shows it, and [onClose] ends it.
 */
class CardPanel(
    private val context: Context,
    val request: JSONObject,
    private val owner: MuseScreen,
    /** A card of the app's own, not Muse's: there is nobody to tell about it. */
    local: Boolean = false,
    private val compact: Boolean = false,
    private val defaultTtlSeconds: Long? = null,
    private val onExpand: (() -> Unit)? = null,
    private val onClose: () -> Unit,
) {
    private val bridge = if (local) null else checkNotNull(DeviceBridge.current)
    private val handler = Handler(Looper.getMainLooper())
    private val job = request.optString("job_id")
    private val title = request.optString("title", context.getString(R.string.app_name))
    private val imageSource = request.optString("image")
    private var worker: java.util.concurrent.ExecutorService? = null
    private var download: Future<*>? = null
    private var imageBitmap: Bitmap? = null
    private var picture: ImageView? = null
    private val timeLimit = Runnable { onClose() }
    private var released = false

    val root: View = build()

    private fun build(): View {
        if (compact) return buildCompact()
        val (scroll, content) = Ui.screenFrame(context)
        content.addView(Ui.twoToneTitle(context, title, "", 30f))
        content.addView(Ui.bodyText(context, 23f).apply { text = request.optString("text") })
        if (imageSource.isNotBlank()) {
            picture = ImageView(context).apply {
                adjustViewBounds = true
                contentDescription = title
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            content.addView(picture)
        }
        val buttons = request.optJSONArray("buttons") ?: JSONArray()
        for (i in 0 until buttons.length()) {
            val button = buttons.getJSONObject(i)
            content.addView(Ui.primaryButton(context, button.getString("label")).apply {
                setOnClickListener {
                    bridge?.emit("screen.action", JSONObject().put("job_id", job).put("id", button.getString("id")))
                }
            })
        }
        content.addView(Ui.secondaryButton(context, context.getString(R.string.close_screen)).apply {
            setOnClickListener { onClose() }
            post { requestFocus() }
        })
        return scroll
    }

    private fun buildCompact(): View {
        val shell = Ui.card(context).apply {
            val pad = context.dp(16)
            setPadding(pad, context.dp(12), pad, context.dp(12))
            elevation = context.dp(8).toFloat()
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        body.addView(Ui.twoToneTitle(context, title, "", 20f))
        val text = request.optString("text")
        if (text.isNotBlank()) {
            body.addView(Ui.bodyText(context, 16f).apply {
                this.text = text
                setPadding(0, context.dp(6), 0, 0)
            })
        }
        if (imageSource.isNotBlank()) {
            picture = ImageView(context).apply {
                adjustViewBounds = true
                maxHeight = context.dp(150)
                contentDescription = title
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(8)
                }
            }
            body.addView(picture)
        }
        val buttons = request.optJSONArray("buttons") ?: JSONArray()
        for (i in 0 until buttons.length()) {
            val button = buttons.getJSONObject(i)
            body.addView(Ui.primaryButton(context, button.getString("label")).apply {
                setOnClickListener {
                    bridge?.emit("screen.action", JSONObject().put("job_id", job).put("id", button.getString("id")))
                }
            })
        }
        val scroll = ScrollView(context).apply {
            addView(body)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        shell.addView(scroll)
        val close = Ui.secondaryButton(context, context.getString(R.string.close_screen)).apply {
            tag = "card_close"
            setOnClickListener { onClose() }
        }
        val footer = if (onExpand != null) {
            val expand = Ui.secondaryButton(context, context.getString(R.string.expand_screen)).apply {
                tag = "card_expand"
                setOnClickListener { onExpand.invoke() }
            }
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                addView(expand, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    topMargin = context.dp(8)
                })
                addView(close, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    topMargin = context.dp(8)
                    marginStart = context.dp(8)
                })
            }
        } else close
        shell.addView(footer)
        return shell
    }

    /** Once, when [root] is on the screen: says so to Muse, and starts the picture and the time limit. */
    fun open() {
        val bridge = bridge ?: return
        bridge.museScreen = java.lang.ref.WeakReference(owner)
        bridge.screen = JSONObject().put("state", "rendered").put("mode", "card").put("job_id", job)
            .put("title", title).put("text", request.optString("text"))
            .put("image_state", if (imageSource.isBlank()) "none" else "loading")
        picture?.let { loadPicture(it) }
        bridge.emit("screen.shown", JSONObject().put("job_id", job))
        val ttl = if (!request.isNull("ttl_s")) request.optLong("ttl_s", 0L) else defaultTtlSeconds
        if (ttl != null && ttl > 0) handler.postDelayed(timeLimit, ttl * 1000)
    }

    /** Stops both. The screen's state becomes "hidden" only if no other Muse screen has taken over. */
    fun release() {
        released = true
        handler.removeCallbacks(timeLimit)
        download?.cancel(true)
        worker?.shutdownNow()
        if (bridge != null && bridge.museScreen.get() === owner) {
            bridge.museScreen.clear()
            bridge.screen = JSONObject().put("state", "hidden").put("job_id", job)
        }
        // The view can still be drawn until its window is detached; let GC
        // release the current bitmap rather than recycling under the renderer.
        imageBitmap = null
    }

    private fun loadPicture(view: ImageView) {
        val executor = Executors.newSingleThreadExecutor().also { worker = it }
        download = executor.submit {
            try {
                val bitmap = loadImage(imageSource)
                handler.post {
                    if (released) bitmap.recycle()
                    else {
                        view.setImageBitmap(bitmap)
                        imageBitmap = bitmap
                        bridge?.screen?.put("image_state", "rendered")
                    }
                }
            } catch (_: Exception) {
                handler.post {
                    if (!released) {
                        bridge?.screen?.put("image_state", "error")
                        bridge?.emit("screen.error", JSONObject().put("job_id", job).put("error", "image unavailable"))
                    }
                }
            }
        }
    }

    private fun loadImage(source: String): Bitmap {
        val uri = DeviceBridge.resourceUri(context, source)
        val data = if (uri.scheme == "file") java.io.File(requireNotNull(uri.path)).inputStream().use { boundedRead(it) }
        else {
            var url = URL(source)
            var bytes: ByteArray? = null
            repeat(5) {
                if (bytes == null) {
                    val connection = url.openConnection() as HttpURLConnection
                    connection.connectTimeout = 8000
                    connection.readTimeout = 8000
                    connection.instanceFollowRedirects = false
                    try {
                        if (connection.responseCode in 300..399) {
                            val redirected = URL(url, connection.getHeaderField("Location") ?: error("missing redirect"))
                            DeviceBridge.resourceUri(context, redirected.toString())
                            require(url.protocol != "https" || redirected.protocol == "https") { "HTTPS downgrade" }
                            url = redirected
                        } else {
                            require(connection.responseCode in 200..299) { "image HTTP failure" }
                            bytes = connection.inputStream.use { boundedRead(it) }
                        }
                    } finally { connection.disconnect() }
                }
            }
            bytes ?: error("too many image redirects")
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        require(bounds.outWidth in 1..16000 && bounds.outHeight in 1..16000)
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (bounds.outWidth / options.inSampleSize > 2048 || bounds.outHeight / options.inSampleSize > 2048) options.inSampleSize *= 2
        return BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: error("image decode failed")
    }
    private fun boundedRead(input: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            check(!Thread.currentThread().isInterrupted)
            val n = input.read(buffer)
            if (n < 0) break
            require(out.size() + n <= 8 * 1024 * 1024) { "image exceeds 8 MiB" }
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}
