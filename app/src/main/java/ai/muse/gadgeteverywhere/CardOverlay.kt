package ai.muse.gadgeteverywhere

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import ai.muse.gadgeteverywhere.Ui.dp
import org.json.JSONObject

/**
 * Muse's card as a floating overlay in the top-left quarter of the screen, so another app
 * (such as a wall dashboard) stays visible and interactive underneath. Main thread only.
 */
@SuppressLint("StaticFieldLeak")   // built from the application context and detached on close
object CardOverlay : MuseScreen {
    const val SETTING = "card_overlay"
    const val DEFAULT_TTL_SETTING = "card_default_ttl_s"
    private const val MARGIN_DP = 16
    private const val MIN_WIDTH_DP = 280
    private const val MIN_HEIGHT_DP = 200

    internal var view: View? = null; private set
    private var panel: CardPanel? = null
    private var appContext: Context? = null

    /** Configured fallback timeout in seconds when Muse omits ttl_s, or null if cards stay open. */
    fun defaultTtlSeconds(context: Context): Long? =
        AppSettings.read(context).optString(DEFAULT_TTL_SETTING).trim().toLongOrNull()?.takeIf { it in 1L..86400L }

    /** Shows [request] in the top-left quarter over other apps. False when overlay access is missing or fails. */
    fun show(context: Context, request: JSONObject, onExpand: () -> Unit): Boolean {
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) return false
        DeviceBridge.current?.museScreen?.get()?.let { if (it !== this) it.closeMuseScreen() }
        closeMuseScreen()
        val themed = ContextThemeWrapper(app, android.R.style.Theme_Material_NoActionBar)
        val metrics = app.resources.displayMetrics
        val margin = app.dp(MARGIN_DP)
        val width = (metrics.widthPixels / 2 - margin * 2).coerceAtLeast(app.dp(MIN_WIDTH_DP))
            .coerceAtMost((metrics.widthPixels - margin * 2).coerceAtLeast(app.dp(MIN_WIDTH_DP)))
        val maxHeight = (metrics.heightPixels / 2 - margin * 2).coerceAtLeast(app.dp(MIN_HEIGHT_DP))
            .coerceAtMost((metrics.heightPixels - margin * 2).coerceAtLeast(app.dp(MIN_HEIGHT_DP)))
        val card = CardPanel(
            themed, request, this, local = false, compact = true,
            defaultTtlSeconds = defaultTtlSeconds(app),
            onExpand = { closeMuseScreen(); onExpand() },
        ) { closeMuseScreen() }
        val container = BoundedFrameLayout(themed, maxHeight).apply {
            tag = "card_overlay"
            addView(card.root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        val windows = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return try {
            windows.addView(container, place(width, margin))
            appContext = app
            view = container
            panel = card
            card.open()
            true
        } catch (_: RuntimeException) {
            card.release()
            false
        }
    }

    override fun closeMuseScreen() {
        val currentPanel = panel
        val currentView = view
        val app = appContext
        panel = null
        view = null
        appContext = null
        currentPanel?.release()
        if (currentView != null && app != null) {
            val windows = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            try { windows.removeViewImmediate(currentView) } catch (_: IllegalArgumentException) { }
        }
    }

    /** Top-left quarter: buttons stay tappable while touches outside pass through to the app underneath. */
    @Suppress("DEPRECATION")
    private fun place(widthPx: Int, marginPx: Int) = WindowManager.LayoutParams(
        widthPx, WindowManager.LayoutParams.WRAP_CONTENT,
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START; x = marginPx; y = marginPx }
}

/** Caps its measured height to [maxHeightPx] so short cards wrap tightly while tall ones scroll inside the quarter. */
private class BoundedFrameLayout(context: Context, private val maxHeightPx: Int) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val size = MeasureSpec.getSize(heightMeasureSpec)
        val capped = when (mode) {
            MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            else -> MeasureSpec.makeMeasureSpec(minOf(size, maxHeightPx), mode)
        }
        super.onMeasure(widthMeasureSpec, capped)
    }
}
