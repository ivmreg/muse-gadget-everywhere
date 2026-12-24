package ai.muse.gadgeteverywhere

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import ai.muse.gadgeteverywhere.Ui.dp

/**
 * Optional floating status pill shown in the top-right corner while a call runs, so full-screen
 * apps (such as kiosk dashboards that hide the status bar) still show call state and Hang up.
 * Hidden while idle and whenever [CallActivity] is visible. Main thread only for views.
 */
@SuppressLint("StaticFieldLeak")   // built from the application context and detached when idle
object CallOverlay {
    const val SETTING = "call_overlay"
    private const val MARGIN_DP = 16

    private val main = Handler(Looper.getMainLooper())
    private var attached = false
    private var appContext: Context? = null
    internal var view: View? = null; private set
    private var dotDrawable: GradientDrawable? = null
    private var statusView: TextView? = null
    private val observer: () -> Unit = { appContext?.let { refresh(it) } }

    fun attach(context: Context) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            if (!attached) {
                attached = true
                CallSession.observe(observer)
            }
            update(app)
        }
    }

    fun detach(context: Context) {
        val app = context.applicationContext
        runOnMain {
            if (attached) {
                attached = false
                CallSession.unobserve(observer)
            }
            hide(app)
            appContext = null
        }
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        runOnMain { update(app) }
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    private fun shouldShow(app: Context): Boolean =
        CallSession.isLive() &&
            !Hardware.isTv(app) &&
            AppSettings.read(app).optBoolean(SETTING, false) &&
            Settings.canDrawOverlays(app) &&
            GadgetApplication.visibleActivity.get() !is CallActivity

    private fun update(app: Context) {
        if (!shouldShow(app)) {
            hide(app)
            return
        }
        if (view == null && !show(app)) return
        val label = when (CallSession.state) {
            "connecting" -> R.string.call_state_connecting
            "thinking" -> R.string.call_state_thinking
            "speaking" -> R.string.call_state_speaking
            else -> if (CallSession.isVideo) R.string.call_state_video else R.string.call_state_listening
        }
        val color = when (CallSession.state) {
            "connecting" -> R.color.warn
            "thinking", "speaking" -> R.color.accent
            else -> R.color.ok
        }
        statusView?.text = app.getString(label)
        dotDrawable?.setColor(app.getColor(color))
    }

    private fun show(app: Context): Boolean {
        val themed = ContextThemeWrapper(app, android.R.style.Theme_Material_NoActionBar)
        val dotSize = themed.dp(10)
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(themed.getColor(R.color.ok))
        }
        val dot = View(themed).apply {
            background = circle
            layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginEnd = themed.dp(10)
            }
        }
        val label = Ui.bodyText(themed, 15f).apply {
            tag = "call_overlay_status"
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setSingleLine(true)
        }
        val statusTap = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(themed.dp(4), themed.dp(4), themed.dp(6), themed.dp(4))
            addView(dot)
            addView(label)
            setOnClickListener {
                app.startActivity(
                    Intent(app, CallActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }
        val hangUp = Ui.secondaryButton(themed, themed.getString(R.string.call_hang_up)).apply {
            tag = "call_overlay_hang_up"
            textSize = 14f
            minHeight = themed.dp(36)
            minimumHeight = themed.dp(36)
            setPadding(themed.dp(12), themed.dp(6), themed.dp(12), themed.dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = themed.dp(10) }
            setOnClickListener { CallSession.hangUp() }
        }
        val pill = LinearLayout(themed).apply {
            tag = "call_overlay"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.card)
            elevation = themed.dp(8).toFloat()
            setPadding(themed.dp(12), themed.dp(8), themed.dp(10), themed.dp(8))
            addView(statusTap)
            addView(hangUp)
        }
        val windows = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return try {
            windows.addView(pill, place(app))
            view = pill
            dotDrawable = circle
            statusView = label
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun hide(app: Context) {
        val current = view ?: return
        view = null
        dotDrawable = null
        statusView = null
        val windows = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try { windows.removeViewImmediate(current) } catch (_: IllegalArgumentException) { }
    }

    @Suppress("DEPRECATION")
    private fun place(context: Context) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        val margin = context.dp(MARGIN_DP)
        x = margin
        y = margin
    }
}
