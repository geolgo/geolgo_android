package com.geolgo.app.device

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Telephony
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import android.util.Log
import com.geolgo.app.service.UsageMeter
import com.geolgo.app.domain.AgreementVersion
import com.geolgo.app.domain.Defaults
import com.geolgo.app.domain.FamilyCommands
import com.geolgo.app.domain.LedgerMath
import com.geolgo.app.domain.TimeKeys
import com.geolgo.app.infra.AppContainer
import com.geolgo.app.infra.LocalPolicyCache
import com.geolgo.app.infra.OfflineEventQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.floor

/**
 * 자녀 기기 감시 서비스 (기능 5 · UC-07 사용시간 관리). device 계층은 원장에 직접 쓰지 않는다(§4-1 금지 5):
 *  1초마다: 지금 켜진 앱 확인 → 약속에 있는 앱이면 (앱 배수 × 시간대 배수 ÷ 60) 토큰을 **잠정** 누적 (UsageMeter)
 *  정산: ① 약속된 앱에서 **나가는 순간** ② 1분마다 ③ 잠정 잔액이 바닥나면 → OfflineEventQueue → UsageService.receiveBatch
 *  고차감 앱(앱 배수 ×2 이상)을 새로 열면 → 3초 고뇌 팝업 (FR-TOK-04)
 *  잔액 1~3 → 경고 팝업 (PPT UC-07 4단계) / 잔액 0 이하 → DeviceControlService.requestBlock (홈 복귀 + 차단 화면)
 *  서버 상태가 없으면(오프라인) 24시간 안에 검증된 LocalPolicyCache 로 잠정 판단 (§4-3)
 *  막힌 이유는 logcat 태그 GelgoMonitor 에 남긴다:  adb logcat -s GelgoMonitor
 */
class UsageMonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private val meter = UsageMeter()
    private var lastFlushAt = 0L
    private var lastReportAt = 0L
    private var lastNotifyAt = 0L
    private var lastBlockAt = 0L
    private var lastPauseAt = 0L
    private var lastTickLogAt = 0L
    private var prevManaged: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppContainer.init(this)
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, Notifications.ID_MONITOR, Notifications.monitor(this, "준비 중…"), type)
        Log.d(TAG, "monitor started (a11y=${OverlayUi.canShow()}, overlayPerm=${DeviceControl.canDrawOverlays(this)}, usage=${AppContainer.usage.hasPermission()})")
        if (loop?.isActive != true) {
            lastFlushAt = System.currentTimeMillis()
            loop = scope.launch {
                while (isActive) {
                    runCatching { tick() }.onFailure { Log.w(TAG, "tick failed: $it") }
                    delay(1_000)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // 남은 사용분을 큐에 넣고 종료 (다음에 연결되면 정산)
        val batches = meter.drain(AppContainer.session.installId, System.currentTimeMillis())
        scope.launch { batches.forEach { OfflineEventQueue.enqueue(it) } }.invokeOnCompletion { scope.cancel() }
        super.onDestroy()
    }

    /** 이 기기의 기본 문자 앱 (제조사마다 다름) — 잠금 중에도 보호자에게 연락할 수 있게 항상 뺀다 (FR-TOK-07) */
    private val defaultSms: String? by lazy { runCatching { Telephony.Sms.getDefaultSmsPackage(this) }.getOrNull() }

    private fun isUnmanaged(pkg: String) =
        pkg == packageName || pkg in Defaults.ALWAYS_EXCLUDED || pkg == defaultSms ||
            pkg.contains("launcher") || pkg.contains("dialer")

    /** 상태가 바뀔 때만 이유를 남긴다 (매초 찍지 않는다) */
    private fun why(msg: String) = Log.d(TAG, msg)

    private suspend fun tick() {
        val usage = AppContainer.usage
        if (!usage.hasPermission()) {
            notifyStatus("사용 정보 접근 권한이 꺼져 있어요")
            val now = System.currentTimeMillis()
            if (now - lastTickLogAt > 30_000) { lastTickLogAt = now; why("사용 정보 접근 권한 없음 → 아무것도 못 센다") }
            return
        }
        val st = AppContainer.store.state.value
        val now = AppContainer.ledger.clock.now()
        if (st != null) LocalPolicyCache.remember(st.agreement, LedgerMath.balance(st))
        val agreement: AgreementVersion = st?.agreement
            ?: LocalPolicyCache.agreement?.takeIf { LocalPolicyCache.isValid() }
            ?: run {
                val t = System.currentTimeMillis()
                if (t - lastTickLogAt > 30_000) { lastTickLogAt = t; why("가족 상태도 24시간 안 캐시도 없음 → 못 센다 (가족 연결·약속 확인)") }
                return
            }
        val serverBalance = st?.let(LedgerMath::balance) ?: LocalPolicyCache.balance

        // 1) 지금 켜진 앱 — 화면이 꺼졌으면 사용 없음(5-10). 앱 전환은 접근성 신호가 더 빠르다
        val screenFg = usage.currentForegroundPackage()
        val fast = if (GelgoAccessibilityService.instance != null) ForegroundSignal.packageName else null
        val fg = (if (screenFg == null) null else fast ?: screenFg)?.takeUnless(::isUnmanaged)
        val hour = st?.let { LedgerMath.currentHour(it, now) } ?: TimeKeys.hourOf(now)
        val rule = agreement.ruleFor(fg)
        val cost = agreement.getMultiplier(fg, hour).toDouble()
        // 두 사람 모두 서명하기 전(약속 활성화 전)에는 세지도 막지도 않는다
        val managed = if (fg != null && rule != null && agreement.fullySigned) fg else null

        // 2) 1초 사용 누적. 잔액이 이미 바닥이거나 우리 팝업이 떠 있는 동안은 세지 않는다
        val blockedBefore = LedgerMath.isBlocked(serverBalance - meter.pendingTokens())
        val counting = !blockedBefore && !OverlayUi.showing
        val left = meter.tick(if (counting) managed else null, rule?.label, cost, now)
        val provisional = serverBalance - meter.pendingTokens() // 잠정 잔액

        // 3) 약속된 앱을 새로 열면 → (고차감 앱이면) 3초 고뇌 팝업
        if (managed != prevManaged && managed != null && rule != null) {
            val wantPopup = rule.multiplier >= 2 && provisional > 0
            val canShow = OverlayUi.canShow() || DeviceControl.canDrawOverlays(this)
            val fresh = !LocalPolicyCache.isConfirmed(managed, now) && now - lastPauseAt > 3_000
            why("앱 진입 $managed 앱배수=${rule.multiplier} 분당=$cost 잔액=$provisional → 팝업 필요=$wantPopup 띄울 수단=$canShow(접근성=${OverlayUi.canShow()}) 새로=$fresh")
            if (wantPopup && canShow && fresh) {
                lastPauseAt = now
                val shown = OverlayUi.canShow() && OverlayUi.showPause(managed, rule.label, cost, provisional)
                if (!shown) startActivity(PauseActivity.intent(this, managed, rule.label, cost, provisional))
            }
        }
        prevManaged = managed

        // 4) 정산: 약속된 앱에서 나갔을 때 · 1분마다 · 잠정 잔액이 바닥나면
        val runsOut = cost > 0 && managed != null && provisional <= 0 && meter.pendingTokens() > 0
        var balance = provisional
        if (left || runsOut || now - lastFlushAt >= 60_000) {
            lastFlushAt = now
            val batches = meter.drain(AppContainer.session.installId, now)
            batches.forEach { OfflineEventQueue.enqueue(it) }
            if (batches.isNotEmpty()) why("정산 ${batches.map { "${it.label}:${it.seconds}초→${it.tokensRequested}토큰" }} (나감=$left)")
            OfflineEventQueue.flush(AppContainer.usageService)?.let { balance = it.balance }
        }

        // 5) 경고 / 차단 (AD-07: [1~3] 경고 · [3 초과] 계속 · [0] 차단)
        if (balance > LedgerMath.LOW_BALANCE) LocalPolicyCache.lowWarned = false
        if (LedgerMath.isLow(balance) && !LocalPolicyCache.lowWarned) {
            LocalPolicyCache.lowWarned = true
            Notifications.warn(this, "토큰이 ${balance}개 남았어요", "곧 잠겨요. 꼭 필요한 앱만 써요.")
            val shown = OverlayUi.canShow() && OverlayUi.showWarn(balance)
            if (!shown && DeviceControl.canDrawOverlays(this)) startActivity(WarnActivity.intent(this, balance))
        }
        if (managed != null && cost > 0 && LedgerMath.isBlocked(balance) && now - lastBlockAt > 2_000) {
            lastBlockAt = now
            why("차단 $managed 잔액=$balance")
            AppContainer.deviceControl.requestBlock(AppContainer.session.installId, managed)
        }

        // 6) 권한 상태 + 설치 앱 목록 보고 (10분마다, 부모가 등록을 시작한 뒤에만) — UC-04 reportPermission
        if (st?.device != null && now - lastReportAt > 10 * 60_000) {
            lastReportAt = now
            runCatching {
                AppContainer.deviceManagement.reportPermission(
                    AppContainer.session.installId, usage.hasPermission(),
                    GelgoAccessibilityService.isEnabled(this), DeviceControl.canDrawOverlays(this), usage.installedApps(),
                )
            }
        }

        notifyStatus(if (managed != null && rule != null) "${rule.label} 사용 중 · 분당 ${fmt(cost)}토큰 · 잔액 $balance" else "잔액 ${balance}토큰")
    }

    private fun notifyStatus(text: String) {
        val now = System.currentTimeMillis()
        if (now - lastNotifyAt < 15_000) return
        lastNotifyAt = now
        if (DeviceControl.canNotify(this)) {
            @Suppress("MissingPermission")
            NotificationManagerCompat.from(this).notify(Notifications.ID_MONITOR, Notifications.monitor(this, text))
        }
    }

    private fun fmt(d: Double) = if (d == floor(d)) d.toInt().toString() else "%.1f".format(d)

    private companion object { const val TAG = "GelgoMonitor" }
}
