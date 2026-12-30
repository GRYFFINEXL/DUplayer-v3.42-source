package com.duplayer.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.duplayer.app.MainActivity
import com.duplayer.app.data.MediaItem
import com.duplayer.app.data.formatDuration
import com.duplayer.app.player.VlcEngine

/**
 * v3.25：返回后可用的「悬浮状态栏」。
 *
 * 复用手机里已授予的「显示在其他应用上层」（SYSTEM_ALERT_WINDOW）权限：
 * 视频 / 音频返回后，除了应用内底部进度条，还能在其它 App 之上保留一条可拖动、
 * 带实时进度条与播放/暂停的小窗；点标题回到当前播放页。
 *
 * 纯 View 实现，不依赖 Compose 生命周期，也不会创建前台服务或后台常驻线程。
 */
object FloatingBarController {

    @Volatile private var root: View? = null
    @Volatile private var engine: VlcEngine? = null
    @Volatile private var item: MediaItem? = null
    private val main = Handler(Looper.getMainLooper())
    private var ticker: Runnable? = null
    private var wm: WindowManager? = null

    fun canDraw(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)

    fun requestPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            val i = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${ctx.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        }
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show(ctx: Context, media: MediaItem, e: VlcEngine) {
        if (!canDraw(ctx)) return
        if (root != null && item?.id == media.id) { engine = e; return }
        hide()
        val app = ctx.applicationContext
        val window = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val density = app.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val bar = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#F0142034"), Color.parseColor("#F00A101C"))
            ).apply {
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#6643E0FF"))
            }
            elevation = dp(8).toFloat()
        }
        val row = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }
        val title = TextView(app).apply {
            text = media.name
            setTextColor(Color.WHITE)
            textSize = 11f
            maxLines = 1
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val time = TextView(app).apply {
            setTextColor(Color.parseColor("#B366E8FF"))
            textSize = 9f
            setPadding(dp(8), 0, dp(4), 0)
        }
        val toggle = ImageButton(app).apply {
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "播放或暂停"
            setImageResource(android.R.drawable.ic_media_pause)
            setColorFilter(Color.parseColor("#66E8FF"))
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            setOnClickListener { runCatching { e.togglePlay() } }
        }
        val close = ImageButton(app).apply {
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "关闭悬浮窗"
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.parseColor("#88FFFFFF"))
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            setOnClickListener { hide() }
        }
        row.addView(title)
        row.addView(time)
        row.addView(toggle)
        row.addView(close)
        val progress = ProgressBar(app, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressDrawable = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#66E8FF"), Color.parseColor("#8C7BFF"))
            )
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3))
        }
        bar.addView(row)
        bar.addView(progress)
        bar.setOnClickListener {
            runCatching {
                val i = Intent(app, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(com.duplayer.app.player.MediaNotification.EXTRA_OPEN_PLAYER, true)
                app.startActivity(i)
            }
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0; y = dp(18)
        }
        // 让小窗可上下拖动，不与点击冲突
        var downY = 0f; var originY = 0; var moved = false
        bar.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = ev.rawY; originY = lp.y; moved = false; false }
                MotionEvent.ACTION_MOVE -> {
                    val d = (downY - ev.rawY).toInt()
                    if (kotlin.math.abs(d) > dp(6)) moved = true
                    if (moved) { lp.y = (originY + d).coerceIn(dp(8), dp(600)); runCatching { wm?.updateViewLayout(root, lp) } }
                    moved
                }
                else -> false
            }
        }

        try {
            window.addView(bar, lp)
            root = bar; wm = window; engine = e; item = media
            val run = object : Runnable {
                override fun run() {
                    val en = engine ?: return
                    if (root == null) return
                    val t = runCatching { en.getTime() }.getOrDefault(0L)
                    val l = runCatching { en.getLength() }.getOrDefault(0L)
                    time.text = "${formatDuration(t)} / ${formatDuration(l)}"
                    progress.progress = if (l > 0) (t * 1000f / l).toInt().coerceIn(0, 1000) else 0
                    val playing = runCatching { en.state.value.playing }.getOrDefault(false)
                    toggle.setImageResource(
                        if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
                    )
                    main.postDelayed(this, 500L)
                }
            }
            ticker = run
            main.post(run)
        } catch (_: Throwable) {
            root = null; wm = null
        }
    }

    fun hide() {
        ticker?.let { main.removeCallbacks(it) }
        ticker = null
        val v = root
        root = null
        if (v != null) runCatching { wm?.removeViewImmediate(v) }
        wm = null
        engine = null
        item = null
    }
}
