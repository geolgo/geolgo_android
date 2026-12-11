package com.geolgo.app.ui

import com.geolgo.app.device.AppIconSync
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.geolgo.app.BuildConfig
import com.geolgo.app.device.DeviceControl
import com.geolgo.app.device.ForegroundSignal
import com.geolgo.app.device.GelgoAccessibilityService
import com.geolgo.app.domain.AgreementVersion
import com.geolgo.app.domain.AiResult
import com.geolgo.app.domain.Decision
import com.geolgo.app.domain.DomainException
import com.geolgo.app.domain.FamilyCommands
import com.geolgo.app.domain.FamilyState
import com.geolgo.app.domain.LedgerMath
import com.geolgo.app.domain.Plan
import com.geolgo.app.domain.ReviewMode
import com.geolgo.app.domain.Role
import com.geolgo.app.domain.newId
import com.geolgo.app.infra.AppContainer
import com.geolgo.app.infra.LocalPolicyCache
import com.geolgo.app.infra.OfflineEventQueue
import com.geolgo.app.service.ChildUsageReport
import com.geolgo.app.service.ParentUsageSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 화면 상태 + 사용자 동작 → «control» 서비스 호출 (ParentApp · ChildApp «boundary» 의 뒤쪽).
 * 화면은 FamilyCommands(도메인 규칙)나 저장소를 직접 부르지 않는다.
 */
class GelgoViewModel(app: Application) : AndroidViewModel(app) {
    private val store = AppContainer.store
    private val ledger = AppContainer.ledger
    private val session = AppContainer.session

    /** [옵서버] 가족 상태가 바뀌면 모든 화면이 다시 그려진다 (커밋된 상태만 흐른다) */
    val family: StateFlow<FamilyState?> = store.state
    val isFirebase = AppContainer.isFirebase
    val backendName = store.backendName

    /** 시연 도구는 디버그 빌드에서만 (원장 불변식 보호) */
    val demoEnabled = BuildConfig.DEBUG

    private val _role = MutableStateFlow(session.role?.let { runCatching { Role.valueOf(it) }.getOrNull() })
    val role: StateFlow<Role?> = _role.asStateFlow()

    private val _hasSession = MutableStateFlow(session.familyId != null)
    val hasSession: StateFlow<Boolean> = _hasSession.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages

    /** 화면용 시계 (자동 지급 남은 시간 등) — 저장소 시계(운영 = 서버 시각) */
    val now: StateFlow<Long> = flow {
        while (true) { emit(ledger.clock.now()); delay(10_000) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ledger.clock.now())

    fun clockNow(): Long = ledger.clock.now()

    fun toast(msg: String) { _messages.tryEmit(msg) }

    /** 서비스 호출. 규칙 위반은 문장 그대로, 그 밖의 실패는 연결 안내 */
    private fun run(ok: String? = null, onOk: (FamilyState?) -> Unit = {}, block: suspend () -> FamilyState?) {
        viewModelScope.launch {
            try {
                val s = block()
                ok?.let(::toast)
                onOk(s)
            } catch (e: DomainException) {
                toast(e.message ?: "할 수 없어요")
            } catch (e: Exception) {
                toast("저장하지 못했어요. 인터넷 연결을 확인해 주세요")
            }
        }
    }

    private fun demo(ok: String? = null, cmd: (FamilyState, Long) -> FamilyState) {
        if (!demoEnabled) return
        run(ok) { ledger.execute(cmd) }
    }

    // ───────────── 시작 · 가족 연결 (UC-01 · UC-02 최소 구현) ─────────────

    fun createFamily(parentName: String, childName: String, myRole: Role) {
        viewModelScope.launch {
            try {
                // 기기 안 저장: 한 폰에 보호자·자녀가 함께 있으니 바로 연결됨
                val s = AppContainer.familyLink.issueInvite(parentName, childName, childLinked = !isFirebase)
                session.familyId = s.familyId
                setRole(myRole)
                _hasSession.value = true
                AppContainer.worker.tick()
            } catch (e: Exception) {
                toast("가족을 만들지 못했어요: ${e.message ?: "연결 확인"}")
            }
        }
    }

    fun joinFamily(code: String, childName: String) {
        viewModelScope.launch {
            try {
                val id = AppContainer.familyLink.findInvite(code) ?: return@launch toast("초대 코드를 찾을 수 없어요")
                session.familyId = id
                store.attach(id)
                withTimeoutOrNull(10_000) { store.state.filterNotNull().first() }
                    ?: return@launch toast("가족 정보를 불러오지 못했어요")
                AppContainer.familyLink.redeemInvite(childName)
                session.joinedAsChild = true
                setRole(Role.CHILD)
                _hasSession.value = true
                toast("가족과 연결됐어요!")
            } catch (e: Exception) {
                toast("연결하지 못했어요: ${e.message ?: "연결 확인"}")
            }
        }
    }

    fun setRole(r: Role) {
        session.role = r.name
        _role.value = r
    }

    fun leaveFamily() {
        DeviceControl.stopMonitor(getApplication())
        session.clear()
        store.attach(null)
        _role.value = null
        _hasSession.value = false
    }

    // ───────────── 기능 2 · 사용량 (UC-08) ─────────────

    /** 부모 화면용 — 앱 이름이 없는 DTO만 돌려준다 (NFR-PRV-03) */
    fun parentSummary(s: FamilyState): ParentUsageSummary = AppContainer.usageQuery.getParentSummary(s, clockNow())

    /** 자녀 화면용 — 앱별 기록 포함 */
    fun childReport(s: FamilyState): ChildUsageReport = AppContainer.usageQuery.getUsageReport(s, clockNow())

    // ───────────── 기능 3 · 공부 인증 (UC-05 전반) ─────────────

    data class StudyTimer(val running: Boolean = false, val accumulatedMs: Long = 0, val startedAt: Long = 0) {
        fun elapsedMs(now: Long): Long = accumulatedMs + if (running) now - startedAt else 0L
    }

    private val _study = MutableStateFlow(StudyTimer())
    val study: StateFlow<StudyTimer> = _study.asStateFlow()

    /** 3-2: 자율 모드에서 다른 앱으로 나가면 타이머 정지 — 접근성 앱 전환 신호를 그대로 쓴다 */
    private val leaveListener: (String) -> Unit = { pkg ->
        if (pkg != getApplication<Application>().packageName && _study.value.running) {
            pauseStudy()
            toast("다른 앱으로 나가서 스톱워치를 멈췄어요")
        }
    }

    init { ForegroundSignal.addListener(leaveListener) }

    override fun onCleared() {
        ForegroundSignal.removeListener(leaveListener)
        super.onCleared()
    }

    val studyGuardOn: Boolean get() = GelgoAccessibilityService.instance != null

    fun startStudy() {
        val t = _study.value
        if (!t.running) _study.value = t.copy(running = true, startedAt = System.currentTimeMillis())
    }

    fun pauseStudy() {
        val t = _study.value
        if (t.running) _study.value = StudyTimer(false, t.elapsedMs(System.currentTimeMillis()))
    }

    fun resetStudy() { _study.value = StudyTimer() }

    /** 시연용: 공부 시간 10분 더하기 */
    fun skipStudy10() {
        if (demoEnabled) _study.value = _study.value.let { it.copy(accumulatedMs = it.accumulatedMs + 10 * 60_000) }
    }

    sealed interface AiDialog {
        data object Checking : AiDialog
        data class Passed(val advance: Int, val rest: Int) : AiDialog
        data object Held : AiDialog
        data class SentToParent(val noSubscription: Boolean, val reward: Int) : AiDialog
    }

    private val _aiDialog = MutableStateFlow<AiDialog?>(null)
    val aiDialog: StateFlow<AiDialog?> = _aiDialog.asStateFlow()
    fun closeAiDialog() { _aiDialog.value = null }

    private fun onAiDone(reward: Int): (AiResult) -> Unit = { result ->
        val a = LedgerMath.advanceOf(reward)
        _aiDialog.value = if (result == AiResult.PASS) AiDialog.Passed(a, reward - a) else AiDialog.Held
    }

    /** submitHomework(id, images) */
    fun submitStudy(subject: String, photo: ByteArray?) {
        val minutes = (_study.value.elapsedMs(System.currentTimeMillis()) / 60_000).toInt()
        if (minutes < 1) return toast("1분 이상 공부해야 인증할 수 있어요")
        val id = newId("hw_")
        viewModelScope.launch {
            try {
                if (photo != null) store.putPhoto(id, photo)
                val sub = AppContainer.homework.submitHomework(id, subject, minutes, photo != null)
                resetStudy()
                showAfterSubmit(sub.reviewMode, sub.reward, sub.id)
            } catch (e: DomainException) {
                toast(e.message ?: "")
            } catch (e: Exception) {
                toast("보내지 못했어요. 인터넷 연결을 확인해 주세요")
            }
        }
    }

    /** 교체 (D-176): 부모 확인 대기 중인 인증의 사진을 다시 낸다 → 먼저 받은 A 회수 */
    fun replaceStudy(oldId: String, photo: ByteArray?) {
        val id = newId("hw_")
        viewModelScope.launch {
            try {
                if (photo != null) store.putPhoto(id, photo)
                val sub = AppContainer.homework.replaceHomework(oldId, id, photo != null)
                toast("사진을 바꿨어요. 먼저 받은 토큰은 돌려주고 다시 확인받아요")
                showAfterSubmit(sub.reviewMode, sub.reward, sub.id)
            } catch (e: DomainException) {
                toast(e.message ?: "")
            } catch (e: Exception) {
                toast("보내지 못했어요. 인터넷 연결을 확인해 주세요")
            }
        }
    }

    private fun showAfterSubmit(mode: ReviewMode, reward: Int, id: String) {
        if (mode == ReviewMode.AI) {
            _aiDialog.value = AiDialog.Checking
            // 결과는 원장 상태로 확인한다 (워커가 다른 기기에서 끝내도 같은 결과)
            viewModelScope.launch {
                val done = withTimeoutOrNull(40_000) {
                    store.state.filterNotNull().first { s -> s.submissions.firstOrNull { it.id == id }?.aiResult != null }
                }
                val sub = done?.submissions?.firstOrNull { it.id == id }
                onAiDone(reward)(sub?.aiResult ?: AiResult.HOLD)
            }
        } else {
            _aiDialog.value = AiDialog.SentToParent(family.value?.subscription?.plan == Plan.NONE, reward)
        }
    }

    suspend fun loadPhoto(submissionId: String): ByteArray? = runCatching { store.getPhoto(submissionId) }.getOrNull()

    // ───────────── 기능 4ⓐ · 부모 확인 (UC-05 후반) ─────────────

    fun approveStudy(id: String) = run("승인했어요 · 남은 토큰을 지급해요") {
        AppContainer.homework.recordParentDecision(id, Decision.APPROVE)
    }

    fun rejectStudy(id: String, reason: String) = run("거절했어요 · 먼저 준 토큰을 회수했어요") {
        AppContainer.homework.recordParentDecision(id, Decision.REJECT, reason)
    }

    // ───────────── 기능 4ⓑ · 부모 직접 지급 (UC-06) ─────────────

    /** grant(childId, amount, reason, key) — key 는 지급 창을 열 때 한 번 만든다(두 번 눌러도 1회) */
    fun grant(amount: Int, reason: String, key: String, onOk: () -> Unit) =
        run("추가 토큰 ${amount}개를 보냈어요", { onOk() }) { AppContainer.tokenGrant.grant(amount, reason, key) }

    // ───────────── 기능 6 · 보상 교환 (UC-09) ─────────────

    fun registerReward(name: String, cost: Int, emoji: String) = run("보상 마켓에 올렸어요") {
        AppContainer.reward.register(name, cost, emoji)
    }

    fun retireReward(id: String, msg: String) = run(msg) { AppContainer.reward.retire(id) }

    /** requestRedemption(childId, rewardId, key) — key 는 확인 창을 열 때 한 번 만든다 */
    fun requestExchange(rewardId: String, key: String) =
        run("신청했어요! 토큰은 바로 빠지고, 못 받게 되면 돌려받아요") { AppContainer.reward.requestRedemption(rewardId, key) }

    fun reportProvided(id: String) = run("제공함으로 표시했어요. 자녀가 받았다고 확인하면 끝나요") { AppContainer.reward.reportProvided(id) }
    fun refuseExchange(id: String) = run("거부했어요 · 토큰을 환불했어요") { AppContainer.reward.refuse(id) }
    fun confirmReceipt(id: String) = run("받았다고 확인했어요") { AppContainer.reward.confirmReceipt(id) }

    // ───────────── 기능 1 · 약속 (UC-03) ─────────────

    fun signCurrent(role: Role, png: String?) = run("서명했어요") { AppContainer.policy.signCurrent(role, png) }

    /** 첫 약속 정하기: 고칠 때마다 바로 저장 → 자녀 폰에도 실시간으로 보인다 */
    fun setupAgreement(draft: AgreementVersion) = run { AppContainer.policy.setupAgreement(draft) }

    fun propose(role: Role, draft: AgreementVersion, png: String?) =
        run("약속 변경을 제안했어요") { AppContainer.policy.proposeRule(role, draft, png) }

    fun signProposal(role: Role, png: String?, onApplied: (Int) -> Unit) {
        val req = family.value?.pendingRequest ?: return toast("서명할 제안이 없어요")
        run(onOk = { s -> if (s?.pendingRequest == null) s?.agreement?.version?.let(onApplied) }) {
            AppContainer.approval.approve(req.id, req.version, role, png)
        }
    }

    fun withdrawProposal(msg: String) = run(msg) { AppContainer.approval.close() }

    // ───────────── 관리 기기 (UC-04) ─────────────

    /** 부모: registerDevice — 자녀 폰에 권한 허용 요청 */
    fun registerDevice() = run("관리 기기 등록을 시작했어요. 자녀 폰에서 권한 3개를 허용하면 끝나요") {
        AppContainer.deviceManagement.registerDevice()
    }

    fun unregisterDevice() = run("관리 기기 등록을 취소했어요") { AppContainer.deviceManagement.unregister() }

    /** 자녀: reportPermission — 권한 3종 결과 + 설치 앱 목록 */
    fun reportPermission(quiet: Boolean = false) {
        val ctx = getApplication<Application>()
        run(if (quiet) null else "보호자에게 권한 상태와 앱 목록을 보냈어요") {
            AppContainer.deviceManagement.reportPermission(
                session.installId, DeviceControl.hasUsageAccess(), DeviceControl.hasAccessibility(ctx),
                DeviceControl.canDrawOverlays(ctx), AppContainer.usage.installedApps(),
            )
        }
        // 앱 아이콘도 같이 올린다 (보호자 폰에 없는 앱도 아이콘이 보이게). 실패해도 조용히 넘어간다
        viewModelScope.launch { runCatching { AppIconSync.upload(ctx) } }
    }

    /** 자녀 폰: 설치 앱 아이콘만 먼저 올린다. 권한이 없어도 되고, 가족에 연결되는 즉시 부른다 (보호자 약속 화면용) */
    fun syncAppIcons() {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            // 앱 목록 → 보호자 약속 화면의 [+ 앱 추가] 후보, 아이콘 → 그 목록의 그림
            runCatching { AppContainer.deviceManagement.reportApps(AppContainer.usage.installedApps()) }
            runCatching { AppIconSync.upload(ctx) }
        }
    }

    val installId: String get() = session.installId
    /** 초대 코드로 연결한 자녀 폰인지 (시연용 역할 바꾸기나 예전 저장 상태로는 권한 온보딩을 띄우지 않는다) */
    val joinedAsChild: Boolean get() = session.joinedAsChild

    // ───────────── 구독 (UC-10, 결제는 가짜) ─────────────

    fun setParentPhone(phone: String) = run("보호자 전화번호를 저장했어요") {
        AppContainer.familyLink.setParentPhone(phone)
    }

    fun setPlan(plan: Plan) = run("구독 상태를 바꿨어요") {
        AppContainer.subscription.purchase(plan) ?: throw DomainException("결제를 확인하지 못했어요. 이전 상태를 유지해요")
    }

    // ───────────── 시연 도구 (BuildConfig.DEBUG 에서만) ─────────────

    fun demoHour(h: Int?) = demo { s, _ -> FamilyCommands.demoSetHour(s, h) }
    fun demoAdd(n: Int) = demo { s, now -> FamilyCommands.demoAdjust(s, n, now) }
    fun demoSetBalance(n: Int) = demo { s, now -> FamilyCommands.demoSetBalance(s, n, now) }
    fun demoResetLlm() = demo("AI 확인 횟수를 초기화했어요") { s, _ -> FamilyCommands.demoResetLlm(s) }
    fun demoExpire24h() {
        if (!demoEnabled) return
        run("24시간이 지난 것으로 처리했어요") {
            ledger.execute { s, now -> FamilyCommands.demoExpireAutoPay(s, now) }
            AppContainer.worker.tick()
            store.state.value
        }
    }
    fun demoUsage10(pkg: String, label: String) {
        if (!demoEnabled) return
        run("가상 사용 10분을 기록했어요") {
            val s = store.state.value ?: return@run null
            val now = clockNow()
            val tokens = s.agreement.getMultiplier(pkg, LedgerMath.currentHour(s, now)) * 10
            AppContainer.usageService.receiveBatch(listOf(
                FamilyCommands.UsageBatch("b-demo-${now / 1000}-$pkg", pkg, label, now - 600_000, now, 600, tokens)))
            store.state.value
        }
    }
    fun demoReset() = demo("처음 상태로 되돌렸어요") { s, now -> FamilyCommands.demoReset(s, now) }

    suspend fun offlineQueueSize() = OfflineEventQueue.size()

    fun confirmApp(pkg: String) = LocalPolicyCache.confirm(pkg)
}
