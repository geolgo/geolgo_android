package com.geolgo.app.device

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.geolgo.app.infra.AppContainer
import com.geolgo.app.infra.LocalPolicyCache

/**
 * 다른 앱 위에 뜨는 화면(3초 팝업 · 경고 · 차단) — **접근성 서비스의 창**(TYPE_ACCESSIBILITY_OVERLAY)으로 띄운다.
 *
 * 왜 Activity 가 아니라 창인가: 백그라운드 서비스가 Activity 를 띄우는 건 안드로이드 10 이후 막히는 경우가 많다
 * (유튜브가 앞에 있는데 팝업이 안 뜨는 증상). 접근성 서비스가 직접 붙이는 창은 그 제약을 받지 않는다.
 * 접근성이 꺼져 있으면 canShow() 가 false → 호출한 쪽이 기존 Activity 방식(PauseActivity 등)으로 대신한다.
 *
 * 화면 구성은 Compose 가 아니라 기본 View — 서비스 안에서는 Compose 생명주기를 따로 맞춰야 해서 단순하게 갔다.
 */
object OverlayUi {
    private const val TAG = "GelgoMonitor"
    private val main = Handler(Looper.getMainLooper())
    private var root: View? = null
    private var wm: WindowManager? = null

    /** 우리 창이 떠 있는 동안: 사용 시간을 세지 않고, 접근성 앱 전환 신호에서 걸고 자신을 무시한다 */
    @Volatile var showing: Boolean = false
        private set

    private const val NAVY = 0xFF0E2470.toInt()
    private const val NIGHT = 0xF208184F.toInt()
    private const val BUTTER = 0xFFFFD866.toInt()
    private const val SOFT = 0xFFC9D3F4.toInt()

    fun canShow(): Boolean = GelgoAccessibilityService.instance != null

    fun dismiss() { showing = false; main.post { removeNow() } }

    private fun removeNow() {
        val v = root ?: return
        runCatching { wm?.removeViewImmediate(v) }
        root = null
        showing = false
    }

    // ───────────────────────── 3초 고뇌 팝업 (FR-TOK-04) ─────────────────────────

    /** [그래도 쓸래요] 는 3초 동안 비활성. 누르면 이 앱은 10분간 다시 묻지 않는다 */
    fun showPause(pkg: String, label: String, perMinute: Double, balance: Int): Boolean = show { ctx ->
        val minutes = if (perMinute > 0) (balance / perMinute).toInt() else 0
        val title = text(ctx, "잠깐! 정말 ${label}을(를) 열까?", 22f, Color.WHITE, bold = true)
        val body = text(ctx, "지금은 분당 ${fmt(perMinute)}토큰이 빠져요.\n남은 토큰 ${balance}개면 약 ${minutes}분 쓸 수 있어요.", 15f, SOFT)
        val stop = button(ctx, "안 쓸래요", primary = false) { dismiss(); GelgoAccessibilityService.goHome() }
        val go = button(ctx, "3초만 생각해요…", primary = true) { LocalPolicyCache.confirm(pkg); dismiss() }
        go.isEnabled = false
        go.alpha = 0.5f
        countdown(go, 3)
        card(ctx, title, body, row(ctx, stop, go))
    }

    private fun countdown(b: Button, left: Int) {
        if (left <= 0) {
            b.text = "그래도 쓸래요"; b.isEnabled = true; b.alpha = 1f
            return
        }
        b.text = "${left}초만 생각해요…"
        main.postDelayed({ if (showing && b.isAttachedToWindow) countdown(b, left - 1) }, 1000)
    }

    // ───────────────────────── 잔액 1~3 경고 (UC-07 4단계) ─────────────────────────

    fun showWarn(balance: Int): Boolean = show { ctx ->
        val title = text(ctx, "토큰이 ${balance}개 남았어요", 22f, Color.WHITE, bold = true)
        val body = text(ctx, "다 쓰면 약속한 앱이 잠겨요. 꼭 필요한 것만 쓰고, 공부하면 다시 벌 수 있어요.", 15f, SOFT)
        val ok = button(ctx, "알겠어요", primary = true) { dismiss() }
        val study = button(ctx, "공부하러 가기", primary = false) { dismiss(); DeviceControl.openGelgo(ctx, "study") }
        card(ctx, title, body, row(ctx, study, ok))
    }

    // ───────────────────────── 차단 화면 (FR-TOK-06) ─────────────────────────

    /** 112 · 119 · 보호자 전화는 항상 가능(5-5). 홈으로 돌려보낸 뒤 이 창을 위에 얹는다 */
    fun showLock(): Boolean = show { ctx ->
        val title = text(ctx, "오늘 토큰을 다 썼어요", 24f, Color.WHITE, bold = true)
        val body = text(ctx, "약속한 만큼 잘 썼어! 앱은 나랑 같이 잠깐 쉬자.\n공부로 토큰을 벌면 바로 다시 열 수 있어.", 15f, SOFT)
        val study = button(ctx, "공부해서 토큰 벌러 가기", primary = true) { dismiss(); DeviceControl.openGelgo(ctx, "study") }
        val close = button(ctx, "닫기", primary = false) { dismiss() }
        val sos = row(
            ctx,
            button(ctx, "112 전화", primary = false) { DeviceControl.dial(ctx, "112") },
            button(ctx, "119 전화", primary = false) { DeviceControl.dial(ctx, "119") },
            button(ctx, "보호자 전화", primary = false) { DeviceControl.dial(ctx, AppContainer.store.state.value?.parentPhone) },
        )
        card(ctx, title, body, study, close, sos)
    }

    // ───────────────────────── 창 붙이기 ─────────────────────────

    private fun show(build: (Context) -> View): Boolean {
        val svc = GelgoAccessibilityService.instance ?: return false
        showing = true
        main.post {
            removeNow()
            showing = true
            val manager = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = FrameLayout(svc).apply {
                setBackgroundColor(NIGHT)
                isFocusable = true
                isFocusableInTouchMode = true
                addView(build(svc))
                // 뒤로가기 = 홈으로
                setOnKeyListener { _, code, ev ->
                    if (code == KeyEvent.KEYCODE_BACK && ev.action == KeyEvent.ACTION_UP) {
                        dismiss(); GelgoAccessibilityService.goHome(); true
                    } else false
                }
            }
            val lp = WindowManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            )
            val added = runCatching { manager.addView(view, lp) }
                .onFailure { Log.w(TAG, "overlay addView failed: ${it.message}") }.isSuccess
            if (added) {
                wm = manager; root = view
                view.requestFocus()
            } else {
                showing = false
            }
        }
        return true
    }

    // ───────────────────────── View 도우미 ─────────────────────────

    private fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    private fun text(ctx: Context, s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(ctx).apply {
        text = s
        textSize = sp
        setTextColor(color)
        gravity = Gravity.CENTER
        setLineSpacing(0f, 1.25f)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(ctx, 8), 0, dp(ctx, 8))
    }

    private fun button(ctx: Context, s: String, primary: Boolean, onClick: () -> Unit) = Button(ctx).apply {
        text = s
        setAllCaps(false)
        setTextColor(if (primary) NAVY else Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(ctx, 16).toFloat()
            setColor(if (primary) BUTTER else 0x33FFFFFF)
        }
        setOnClickListener { onClick() }
    }

    private fun row(ctx: Context, vararg items: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        items.forEach {
            addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
            })
        }
    }

    private fun card(ctx: Context, vararg items: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, 24), dp(ctx, 24), dp(ctx, 24), dp(ctx, 24))
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        items.forEach { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
    }

    private fun fmt(d: Double) = if (d == Math.floor(d)) d.toInt().toString() else "%.1f".format(d)
}
