package com.geolgo.app.whitebox

import com.geolgo.app.domain.*
import com.geolgo.app.service.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 걸고 — domain · service 계층 화이트박스 단위 시험 테스트 드라이버 (main ea4d759 기준)
 *
 * 드라이버가 하는 일
 *   1) 시험 대상의 상태(FamilyState)나 서비스 객체를 만든다 (서비스는 메모리 저장소 · 가짜 어댑터로)
 *   2) 케이스 표의 변수 값으로 메서드를 하나씩 부른다
 *   3) 실제 결과를 기대 결과와 비교해 표로 출력한다
 *
 * 케이스는 코드의 분기(if · when · 범위 검사)마다 참·거짓을 한 번 이상 타고,
 * 범위가 있는 값은 경계 바로 안쪽과 바깥쪽을 함께 넣었다.
 * 케이스 ID는 결과 문서 「단위별 화이트박스 케이스」 표와 같다.
 *
 * 실행: ./gradlew testDebugUnitTest --tests "com.geolgo.app.whitebox.WhiteBoxDriver"
 *       (Android Studio에서는 클래스 옆 ▶ 버튼) — 결과 표는 테스트 리포트의 Standard output
 */
class WhiteBoxDriver {

    // ───────────────────────── 드라이버 뼈대 ─────────────────────────

    data class Case(val id: String, val unit: String, val input: String, val expected: String, val run: () -> String)

    data class Result(val case: Case, val actual: String) {
        val pass: Boolean get() = case.expected == actual
    }

    private val t0 = 1_795_000_000_000L
    private val day = TimeKeys.DAY_MS
    private val yt = "com.google.android.youtube"
    private val insta = "com.instagram.android"
    private val kakao = "com.kakao.talk"
    private val duo = "com.duolingo"

    private fun fresh(plan: Plan = Plan.TRIAL): FamilyState =
        FamilyCommands.setPlan(Defaults.newFamily("fam_wb", "엄마", "하윤", "123456", true, t0), plan, t0)

    /** 첫 약속에 두 사람이 서명한 상태 */
    private fun signed(s: FamilyState = fresh()): FamilyState =
        FamilyCommands.signCurrentAgreement(FamilyCommands.signCurrentAgreement(s, Role.PARENT, null, t0), Role.CHILD, null, t0)

    /** 잔액을 정확히 n으로 맞춘다 (음수 포함). 잔액 칸이 없으므로 거래로만 맞춘다 */
    private fun bal(s: FamilyState, n: Int) = FamilyCommands.demoAdjust(s, n - LedgerMath.balance(s), t0)
    private fun b(s: FamilyState) = LedgerMath.balance(s)

    private inline fun err(block: () -> String): String =
        try { block() } catch (e: DomainException) { "예외" }

    private fun same(before: FamilyState, after: FamilyState) = if (before === after) "변경 없음" else "변경됨"

    /** AI 통과까지 (TRIAL, 공부 m분 → T = m, A = ⌈T/2⌉) */
    private fun aiPassed(m: Int): FamilyState =
        FamilyCommands.applyAiResult(FamilyCommands.submitStudy(fresh(), "hw", "수학", m, true, t0), "hw", AiResult.PASS, t0)

    /** 부모 확인 대기, A = 0 (구독 없음) */
    private fun parentReview(m: Int): FamilyState = FamilyCommands.submitStudy(fresh(Plan.NONE), "hw", "수학", m, true, t0)

    private fun sub(s: FamilyState, id: String = "hw") = s.submissions.single { it.id == id }

    private fun withReward(cost: Int, status: RewardStatus = RewardStatus.ACTIVE): FamilyState =
        fresh().copy(rewards = listOf(RewardItem("rw", "영화", cost, "movie", status, Role.PARENT, t0)))

    // ── 서비스 시험용 스텁: 메모리 저장소 · 알림 기록 · 가짜 어댑터 ──

    private inner class MemStore(init: FamilyState) : IFamilyStore {
        var clockNow = t0
        private val m = Mutex()
        private val _s = MutableStateFlow<FamilyState?>(init)
        override val state: StateFlow<FamilyState?> = _s
        override val backendName = "mem"
        override val clock = IClock { clockNow }
        override fun attach(familyId: String?) {}
        override suspend fun update(command: (FamilyState) -> FamilyState): FamilyState = m.withLock {
            val cur = _s.value!!
            val next = command(cur)
            if (next === cur) cur else next.copy(revision = cur.revision + 1).also { _s.value = it }
        }
        override suspend fun archiveTransactions(key: String, txs: List<TokenTransaction>) {}
        override suspend fun createFamily(parentName: String, childName: String, childLinked: Boolean) = _s.value!!
        override suspend fun findFamilyByInvite(code: String): String? = null
        override suspend fun putPhoto(submissionId: String, jpeg: ByteArray) {}
        override suspend fun getPhoto(submissionId: String): ByteArray? = null
    }

    private class PushLog : IPushSender {
        val sent = mutableListOf<String>()
        override fun send(to: Role, message: String) { sent += message }
    }

    private val brokenCollector = object : IUsageCollector {
        override fun hasPermission() = true
        override fun getUsageEvents(from: Long, to: Long) = emptyList<ForegroundEvent>()
        override fun currentForegroundPackage(): String? = null
        override fun installedApps() = emptyList<DeviceApp>()
        override fun sendBlockCommand(deviceId: String, packageName: String): OsResult = throw IllegalStateException("접근성 꺼짐")
    }

    private val declinedPayment = object : IPaymentVerifier {
        override suspend fun verify(plan: Plan) = false
    }

    private fun batch(id: String, req: Int, pkg: String = yt) =
        FamilyCommands.UsageBatch(id, pkg, "유튜브", t0, t0 + 60_000, 60, req)

    // ───────────────────────── 케이스 표 ─────────────────────────

    private val cases: List<Case> = buildList {

        // U1. LedgerMath.isLow · isBlocked — 경고 1..3, 차단 ≤ 0
        add(Case("LB-01", "LedgerMath.isLow", "balance = 4", "false") { LedgerMath.isLow(4).toString() })
        add(Case("LB-02", "LedgerMath.isLow", "balance = 3 (경계)", "true") { LedgerMath.isLow(3).toString() })
        add(Case("LB-03", "LedgerMath.isLow", "balance = 1 (경계)", "true") { LedgerMath.isLow(1).toString() })
        add(Case("LB-04", "LedgerMath.isLow", "balance = 0", "false") { LedgerMath.isLow(0).toString() })
        add(Case("LB-05", "LedgerMath.isBlocked", "balance = 1", "false") { LedgerMath.isBlocked(1).toString() })
        add(Case("LB-06", "LedgerMath.isBlocked", "balance = 0 (경계)", "true") { LedgerMath.isBlocked(0).toString() })
        add(Case("LB-07", "LedgerMath.isBlocked", "balance = -5 (회수 후)", "true") { LedgerMath.isBlocked(-5).toString() })

        // U2. LedgerMath.advanceOf · studyReward — A = ⌈T/2⌉, T = ⌊분 × 환산율⌋
        add(Case("AV-01", "LedgerMath.advanceOf", "T = 0", "0") { LedgerMath.advanceOf(0).toString() })
        add(Case("AV-02", "LedgerMath.advanceOf", "T = 1", "1") { LedgerMath.advanceOf(1).toString() })
        add(Case("AV-03", "LedgerMath.advanceOf", "T = 30 (짝수)", "15") { LedgerMath.advanceOf(30).toString() })
        add(Case("AV-04", "LedgerMath.advanceOf", "T = 31 (홀수, 올림)", "16") { LedgerMath.advanceOf(31).toString() })
        add(Case("AV-05", "LedgerMath.studyReward", "41분 × 0.5", "20") { LedgerMath.studyReward(41, 0.5).toString() })
        add(Case("AV-06", "LedgerMath.studyReward", "1분 × 0.5", "0") { LedgerMath.studyReward(1, 0.5).toString() })
        add(Case("AV-07", "LedgerMath.studyReward", "30분 × 2.0", "60") { LedgerMath.studyReward(30, 2.0).toString() })

        // U3. TimeSlotRule.contains · getMultiplier — 경로 P1 start < end / P2 자정을 넘는 구간
        val dayS = TimeSlotRule("day", "낮", 6, 15, 1.0)
        val night = TimeSlotRule("night", "밤", 22, 6, 2.0)
        add(Case("TS-01", "TimeSlotRule.contains", "낮(6~15), hour = 5", "false") { dayS.contains(5).toString() })
        add(Case("TS-02", "TimeSlotRule.contains", "낮(6~15), hour = 6", "true") { dayS.contains(6).toString() })
        add(Case("TS-03", "TimeSlotRule.contains", "낮(6~15), hour = 14", "true") { dayS.contains(14).toString() })
        add(Case("TS-04", "TimeSlotRule.contains", "낮(6~15), hour = 15", "false") { dayS.contains(15).toString() })
        add(Case("TS-05", "TimeSlotRule.contains", "밤(22~6), hour = 21", "false") { night.contains(21).toString() })
        add(Case("TS-06", "TimeSlotRule.contains", "밤(22~6), hour = 22", "true") { night.contains(22).toString() })
        add(Case("TS-07", "TimeSlotRule.contains", "밤(22~6), hour = 0", "true") { night.contains(0).toString() })
        add(Case("TS-08", "TimeSlotRule.contains", "밤(22~6), hour = 5", "true") { night.contains(5).toString() })
        add(Case("TS-09", "TimeSlotRule.contains", "밤(22~6), hour = 6", "false") { night.contains(6).toString() })
        add(Case("TS-10", "TimeSlotRule.getMultiplier", "밤(×2), hour = 23 (구간 안)", "2") { night.getMultiplier(23).toString() })
        add(Case("TS-11", "TimeSlotRule.getMultiplier", "밤(×2), hour = 12 (구간 밖)", "1") { night.getMultiplier(12).toString() })

        // U4. AgreementVersion.getMultiplier(app, hour) · AppRule.getMultiplier — 규칙 없음 / 있음
        val a = fresh().agreement
        add(Case("MU-01", "AgreementVersion.getMultiplier", "유튜브(×2), 10시", "2") { a.getMultiplier(yt, 10).toString() })
        add(Case("MU-02", "AgreementVersion.getMultiplier", "유튜브(×2), 23시(밤 ×2)", "4") { a.getMultiplier(yt, 23).toString() })
        add(Case("MU-03", "AgreementVersion.getMultiplier", "인스타(×3), 23시", "6") { a.getMultiplier(insta, 23).toString() })
        add(Case("MU-04", "AgreementVersion.getMultiplier", "듀오링고(×0), 23시", "0") { a.getMultiplier(duo, 23).toString() })
        add(Case("MU-05", "AgreementVersion.getMultiplier", "약속에 없는 앱", "0") { a.getMultiplier("com.unknown", 10).toString() })
        add(Case("MU-06", "AgreementVersion.getMultiplier", "app = null (화면 꺼짐)", "0") { a.getMultiplier(null, 10).toString() })
        add(Case("MU-07", "AppRule.getMultiplier", "유튜브 규칙에 다른 앱 이름", "0") { a.ruleFor(yt)!!.getMultiplier(kakao).toString() })

        // U5. Subscription.llmLeft — PAID / TRIAL 기간 안 / TRIAL 만료 / NONE, 주 바뀜
        val until = t0 + 10 * day
        val wk = TimeKeys.weekKey(t0)
        add(Case("SB-01", "Subscription.llmLeft", "PAID", "무제한") { Subscription(Plan.PAID).llmLeft(t0).let { if (it == Int.MAX_VALUE) "무제한" else "$it" } })
        add(Case("SB-02", "Subscription.llmLeft", "TRIAL, 이번 주 0회 사용", "3") { Subscription(Plan.TRIAL, until).llmLeft(t0).toString() })
        add(Case("SB-03", "Subscription.llmLeft", "TRIAL, 이번 주 3회 사용", "0") { Subscription(Plan.TRIAL, until, wk, 3).llmLeft(t0).toString() })
        add(Case("SB-04", "Subscription.llmLeft", "TRIAL, now = trialUntil (경계)", "3") { Subscription(Plan.TRIAL, t0).llmLeft(t0).toString() })
        add(Case("SB-05", "Subscription.llmLeft", "TRIAL, now = trialUntil + 1ms", "0") { Subscription(Plan.TRIAL, t0).llmLeft(t0 + 1).toString() })
        add(Case("SB-06", "Subscription.llmLeft", "NONE", "0") { Subscription(Plan.NONE, until).llmLeft(t0).toString() })
        add(Case("SB-07", "Subscription.llmLeft", "TRIAL, 지난주 3회 → 이번 주", "3") { Subscription(Plan.TRIAL, until + 7 * day, wk, 3).llmLeft(t0 + 7 * day).toString() })

        // U6. FamilyCommands.postOnce · grantDailyBase — 같은 키면 생략
        add(Case("PO-01", "postOnce", "새 키 k1, +10", "잔액 10") {
            "잔액 " + b(FamilyCommands.postOnce(fresh(), TokenTransaction("k1", TxType.DEMO_ADJUST, 10, "t", t0))) })
        add(Case("PO-02", "postOnce", "같은 키 k1 두 번", "변경 없음") {
            val s = FamilyCommands.postOnce(fresh(), TokenTransaction("k1", TxType.DEMO_ADJUST, 10, "t", t0))
            same(s, FamilyCommands.postOnce(s, TokenTransaction("k1", TxType.DEMO_ADJUST, 99, "t", t0))) })
        add(Case("DB-01", "grantDailyBase", "기본 60, 오늘 처음", "잔액 60") { "잔액 " + b(FamilyCommands.grantDailyBase(fresh(), t0)) })
        add(Case("DB-02", "grantDailyBase", "같은 날 두 번째", "변경 없음") {
            val s = FamilyCommands.grantDailyBase(fresh(), t0); same(s, FamilyCommands.grantDailyBase(s, t0 + 1000)) })
        add(Case("DB-03", "grantDailyBase", "기본 토큰 0", "변경 없음") {
            val s = fresh().let { it.copy(agreement = it.agreement.copy(dailyBaseTokens = 0)) }; same(s, FamilyCommands.grantDailyBase(s, t0)) })
        add(Case("DB-04", "grantDailyBase", "다음 날", "잔액 120") {
            "잔액 " + b(FamilyCommands.grantDailyBase(FamilyCommands.grantDailyBase(fresh(), t0), t0 + day)) })

        // U7. FamilyCommands.recordUsage — 같은 배치 / 차감 = 요청을 [0, 잔액]으로 자름 / 차감 > 0일 때만 거래
        add(Case("RU-01", "recordUsage", "잔액 5, 요청 2", "잔액 3, 차감 2") {
            val r = FamilyCommands.recordUsage(bal(fresh(), 5), batch("u1", 2)); "잔액 ${b(r)}, 차감 ${r.usage.last().tokens}" })
        add(Case("RU-02", "recordUsage", "같은 배치 ID 재전송", "변경 없음") {
            val s = FamilyCommands.recordUsage(bal(fresh(), 5), batch("u1", 2)); same(s, FamilyCommands.recordUsage(s, batch("u1", 2))) })
        add(Case("RU-03", "recordUsage", "잔액 3, 요청 10 (초과)", "잔액 0, 차감 3") {
            val r = FamilyCommands.recordUsage(bal(fresh(), 3), batch("u1", 10)); "잔액 ${b(r)}, 차감 ${r.usage.last().tokens}" })
        add(Case("RU-04", "recordUsage", "잔액 0, 요청 2", "잔액 0, 기록 1건, 거래 없음") {
            val s = bal(fresh(), 0); val r = FamilyCommands.recordUsage(s, batch("u1", 2))
            "잔액 ${b(r)}, 기록 ${r.usage.size}건, " + if (r.transactions.size == s.transactions.size) "거래 없음" else "거래 생김" })
        add(Case("RU-05", "recordUsage", "잔액 -5 (회수 후), 요청 2", "잔액 -5") { "잔액 " + b(FamilyCommands.recordUsage(bal(fresh(), -5), batch("u1", 2))) })
        add(Case("RU-06", "recordUsage", "잔액 5, 요청 -3 (비정상)", "잔액 5") { "잔액 " + b(FamilyCommands.recordUsage(bal(fresh(), 5), batch("u1", -3))) })

        // U8. FamilyCommands.grant(amount, reason, key) — 키 사용됨 → 사유 → 금액 범위 순서
        fun grant(amount: Int, reason: String, key: String = "g1", s: FamilyState = fresh()) =
            err { "잔액 " + b(FamilyCommands.grant(s, amount, reason, key, t0)) }
        add(Case("GR-01", "grant", "사유 = 빈 문자열", "예외") { grant(10, "") })
        add(Case("GR-02", "grant", "사유 = 공백만", "예외") { grant(10, "   ") })
        add(Case("GR-03", "grant", "amount = 0", "예외") { grant(0, "칭찬") })
        add(Case("GR-04", "grant", "amount = 1", "잔액 1") { grant(1, "칭찬") })
        add(Case("GR-05", "grant", "amount = 1000", "잔액 1000") { grant(1000, "칭찬") })
        add(Case("GR-06", "grant", "amount = 1001", "예외") { grant(1001, "칭찬") })
        add(Case("GR-07", "grant", "amount = -5", "예외") { grant(-5, "칭찬") })
        add(Case("GR-08", "grant", "같은 키로 두 번 (+10)", "잔액 10") {
            grant(10, "칭찬", "g1", FamilyCommands.grant(fresh(), 10, "칭찬", "g1", t0)) })
        add(Case("GR-09", "grant", "같은 키, 두 번째는 사유 없이", "잔액 10") {
            grant(10, "", "g1", FamilyCommands.grant(fresh(), 10, "칭찬", "g1", t0)) })
        add(Case("GR-10", "grant", "사유 = \" 숙제 \" (앞뒤 공백)", "저장된 사유 = 숙제") {
            "저장된 사유 = " + FamilyCommands.grant(fresh(), 5, " 숙제 ", "g1", t0).transactions.last().reason })

        // U9. FamilyCommands.submitStudy + HomeworkReviewContext — 같은 ID / minutes < 1 / 전략 선택
        add(Case("SS-01", "submitStudy", "minutes = 0", "예외") { err { FamilyCommands.submitStudy(fresh(), "hw", "수학", 0, true, t0).submissions.size.toString() } })
        add(Case("SS-02", "submitStudy", "minutes = 1, TRIAL", "AI_CHECKING, T=1, AI사용 1, 자동지급 없음") {
            val s = FamilyCommands.submitStudy(fresh(), "hw", "수학", 1, true, t0)
            "${sub(s).status}, T=${sub(s).reward}, AI사용 ${s.subscription.weeklyLLMCount}, 자동지급 " + (sub(s).autoPayDueAt?.let { "있음" } ?: "없음") })
        add(Case("SS-03", "submitStudy", "같은 ID 두 번 제출", "변경 없음") {
            val s = FamilyCommands.submitStudy(fresh(), "hw", "수학", 10, true, t0); same(s, FamilyCommands.submitStudy(s, "hw", "수학", 10, true, t0)) })
        add(Case("SS-04", "submitStudy", "구독 NONE", "PARENT_REVIEW, A=0, 자동지급 +24h") {
            val s = parentReview(10); "${sub(s).status}, A=${sub(s).advancePaid}, 자동지급 " + if (sub(s).autoPayDueAt == t0 + day) "+24h" else "${sub(s).autoPayDueAt}" })
        add(Case("SS-05", "submitStudy", "TRIAL, 이번 주 4번째", "PARENT") {
            var s = fresh(); repeat(4) { i -> s = FamilyCommands.submitStudy(s, "h$i", "수학", 10, true, t0 + i) }; s.submissions.last().reviewMode.toString() })
        add(Case("SS-06", "submitStudy", "PAID, 이번 주 10번째", "AI") {
            var s = fresh(Plan.PAID); repeat(10) { i -> s = FamilyCommands.submitStudy(s, "h$i", "수학", 10, true, t0 + i) }; s.submissions.last().reviewMode.toString() })
        add(Case("SS-07", "submitStudy", "TRIAL 만료 후 (31일째)", "PARENT") {
            sub(FamilyCommands.submitStudy(fresh(), "hw", "수학", 10, true, t0 + 31 * day)).reviewMode.toString() })

        // U10. FamilyCommands.applyAiResult — 없음 / AI_CHECKING 아님 / PASS / HOLD
        add(Case("AI-01", "applyAiResult", "없는 제출 ID", "변경 없음") { val s = fresh(); same(s, FamilyCommands.applyAiResult(s, "x", AiResult.PASS, t0)) })
        add(Case("AI-02", "applyAiResult", "PASS, T = 31", "ADVANCE_PAID, A=16, 잔액 16, 자동지급 +24h") {
            val s = aiPassed(31); "${sub(s).status}, A=${sub(s).advancePaid}, 잔액 ${b(s)}, 자동지급 " + if (sub(s).autoPayDueAt == t0 + day) "+24h" else "?" })
        add(Case("AI-03", "applyAiResult", "PASS, T = 1 (A 올림 = 1)", "ADVANCE_PAID, A=1, 잔액 1") {
            val s = aiPassed(1); "${sub(s).status}, A=${sub(s).advancePaid}, 잔액 ${b(s)}" })
        add(Case("AI-04", "applyAiResult", "PASS, T = 0 (1분 × 0.5)", "ADVANCE_PAID, A=0, 거래 없음") {
            val s0 = fresh().let { it.copy(agreement = it.agreement.copy(studyRewardRate = 0.5)) }
            val s1 = FamilyCommands.submitStudy(s0, "hw", "수학", 1, true, t0)
            val s = FamilyCommands.applyAiResult(s1, "hw", AiResult.PASS, t0)
            "${sub(s).status}, A=${sub(s).advancePaid}, " + if (s.transactions.size == s1.transactions.size) "거래 없음" else "거래 생김" })
        add(Case("AI-05", "applyAiResult", "HOLD (FAIL·불확실·30초 초과)", "PARENT_REVIEW, A=0, 자동지급 +24h") {
            val s = FamilyCommands.applyAiResult(FamilyCommands.submitStudy(fresh(), "hw", "수학", 30, true, t0), "hw", AiResult.HOLD, t0)
            "${sub(s).status}, A=${sub(s).advancePaid}, 자동지급 " + if (sub(s).autoPayDueAt == t0 + day) "+24h" else "?" })
        add(Case("AI-06", "applyAiResult", "이미 선지급된 건에 PASS 재전달", "변경 없음") { val s = aiPassed(40); same(s, FamilyCommands.applyAiResult(s, "hw", AiResult.PASS, t0)) })

        // U11. FamilyCommands.recordParentDecision — 없음 / AI 확인 중 / 처리됨 / 승인(rest>0, =0) / 반려(사유, 회수, 음수)
        fun decide(s: FamilyState, d: Decision, r: String? = null) = FamilyCommands.recordParentDecision(s, "hw", d, r, t0)
        add(Case("PD-01", "recordParentDecision", "없는 제출 ID", "예외") { err { same(fresh(), FamilyCommands.recordParentDecision(fresh(), "x", Decision.APPROVE, null, t0)) } })
        add(Case("PD-02", "recordParentDecision", "AI 판독 중인 건", "예외") {
            err { same(fresh(), decide(FamilyCommands.submitStudy(fresh(), "hw", "수학", 10, true, t0), Decision.APPROVE)) } })
        add(Case("PD-03", "recordParentDecision", "승인, T=31, A=16", "APPROVED, 잔액 31") { val s = decide(aiPassed(31), Decision.APPROVE); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("PD-04", "recordParentDecision", "승인, T=30, A=0", "APPROVED, 잔액 30") { val s = decide(parentReview(30), Decision.APPROVE); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("PD-05", "recordParentDecision", "승인, T=1, A=1 (남은 지급 0)", "APPROVED, 거래 없음") {
            val s0 = aiPassed(1); val s = decide(s0, Decision.APPROVE)
            "${sub(s).status}, " + if (s.transactions.size == s0.transactions.size) "거래 없음" else "거래 생김" })
        add(Case("PD-06", "recordParentDecision", "반려, 사유 = null", "예외") { err { same(fresh(), decide(aiPassed(30), Decision.REJECT, null)) } })
        add(Case("PD-07", "recordParentDecision", "반려, 사유 = 공백만", "예외") { err { same(fresh(), decide(aiPassed(30), Decision.REJECT, "  ")) } })
        add(Case("PD-08", "recordParentDecision", "반려, A=16, 잔액 16", "REJECTED, 잔액 0") { val s = decide(aiPassed(31), Decision.REJECT, "사진 흐림"); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("PD-09", "recordParentDecision", "반려, A=16, 잔액 5 (모자람)", "REJECTED, 잔액 -11") {
            val s = decide(bal(aiPassed(31), 5), Decision.REJECT, "사진 흐림"); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("PD-10", "recordParentDecision", "반려, A=0", "REJECTED, 잔액 0, 거래 없음") {
            val s0 = parentReview(30); val s = decide(s0, Decision.REJECT, "안 함")
            "${sub(s).status}, 잔액 ${b(s)}, " + if (s.transactions.size == s0.transactions.size) "거래 없음" else "거래 생김" })
        add(Case("PD-11", "recordParentDecision", "이미 승인된 건을 다시 승인", "변경 없음") { val s = decide(aiPassed(31), Decision.APPROVE); same(s, decide(s, Decision.APPROVE)) })

        // U12. FamilyCommands.autoPayOnTimeout · autoPayAllDue — 없음 / 기한 없음 / 기한 전 / 대기 아님 / 지급
        add(Case("AU-01", "autoPayOnTimeout", "없는 제출 ID", "변경 없음") { val s = fresh(); same(s, FamilyCommands.autoPayOnTimeout(s, "x", t0 + day)) })
        add(Case("AU-02", "autoPayOnTimeout", "AI 판독 중 (기한 없음)", "변경 없음") {
            val s = FamilyCommands.submitStudy(fresh(), "hw", "수학", 10, true, t0); same(s, FamilyCommands.autoPayOnTimeout(s, "hw", t0 + 2 * day)) })
        add(Case("AU-03", "autoPayOnTimeout", "now = 기한 − 1ms", "변경 없음") { val s = aiPassed(30); same(s, FamilyCommands.autoPayOnTimeout(s, "hw", t0 + day - 1)) })
        add(Case("AU-04", "autoPayOnTimeout", "now = 기한, T=30, A=15", "AUTO_APPROVED, 잔액 30") {
            val s = FamilyCommands.autoPayOnTimeout(aiPassed(30), "hw", t0 + day); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("AU-05", "autoPayOnTimeout", "A=0 부모 확인 대기, 24시간 경과", "AUTO_APPROVED, 잔액 30") {
            val s = FamilyCommands.autoPayOnTimeout(parentReview(30), "hw", t0 + day); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("AU-06", "autoPayOnTimeout", "자동 지급 후 다시 실행", "변경 없음") {
            val s = FamilyCommands.autoPayOnTimeout(aiPassed(30), "hw", t0 + day); same(s, FamilyCommands.autoPayOnTimeout(s, "hw", t0 + 2 * day)) })
        add(Case("AU-07", "autoPayAllDue", "기한 지난 2건 + 안 지난 1건", "자동 지급 2건, 대기 1건, 잔액 30") {
            var s = fresh(Plan.NONE)
            s = FamilyCommands.submitStudy(s, "a", "수학", 10, true, t0)
            s = FamilyCommands.submitStudy(s, "b", "수학", 20, true, t0)
            s = FamilyCommands.submitStudy(s, "c", "수학", 30, true, t0 + 2 * TimeKeys.HOUR_MS)
            val r = FamilyCommands.autoPayAllDue(s, t0 + day)
            "자동 지급 ${r.submissions.count { it.status == SubmissionStatus.AUTO_APPROVED }}건, 대기 ${r.submissions.count { it.waitingForParent }}건, 잔액 ${b(r)}" })

        // U13. FamilyCommands.replaceSubmission — 새 ID 중복 / 이전 없음 / 대기 아님 / 교체(+회수, 음수)
        fun replace(s: FamilyState) = FamilyCommands.replaceSubmission(s, "hw", "hw2", true, t0)
        add(Case("RS-01", "replaceSubmission", "새 ID가 이미 있음", "변경 없음") { val s = replace(aiPassed(31)); same(s, FamilyCommands.replaceSubmission(s, "hw", "hw2", true, t0)) })
        add(Case("RS-02", "replaceSubmission", "이전 제출 없음", "예외") { err { same(fresh(), replace(fresh())) } })
        add(Case("RS-03", "replaceSubmission", "이전 제출이 이미 승인됨", "예외") {
            err { same(fresh(), replace(FamilyCommands.recordParentDecision(aiPassed(31), "hw", Decision.APPROVE, null, t0))) } })
        add(Case("RS-04", "replaceSubmission", "A=16, 잔액 16, TRIAL", "이전 SUPERSEDED, 잔액 0, 새 AI_CHECKING T=31") {
            val s = replace(aiPassed(31)); "이전 ${sub(s).status}, 잔액 ${b(s)}, 새 ${sub(s, "hw2").status} T=${sub(s, "hw2").reward}" })
        add(Case("RS-05", "replaceSubmission", "A=16, 잔액 5 (모자람)", "잔액 -11") { "잔액 " + b(replace(bal(aiPassed(31), 5))) })
        add(Case("RS-06", "replaceSubmission", "A=0, 구독 없음", "이전 SUPERSEDED, 잔액 0, 새 PARENT_REVIEW") {
            val s = replace(parentReview(30)); "이전 ${sub(s).status}, 잔액 ${b(s)}, 새 ${sub(s, "hw2").status}" })

        // U14. 보상 — addReward · requestRedemption · reportProvided · confirmReceipt · refuseRedemption
        fun addRw(by: Role, name: String, cost: Int) = err { FamilyCommands.addReward(fresh(), by, name, cost, "gift", t0).rewards.last().status.toString() }
        add(Case("RW-01", "addReward", "자녀가 등록", "예외") { addRw(Role.CHILD, "레고", 500) })
        add(Case("RW-02", "addReward", "이름 = 공백만", "예외") { addRw(Role.PARENT, "  ", 100) })
        add(Case("RW-03", "addReward", "가격 = 0", "예외") { addRw(Role.PARENT, "자전거", 0) })
        add(Case("RW-04", "addReward", "가격 = 1", "ACTIVE") { addRw(Role.PARENT, "자전거", 1) })
        add(Case("RW-05", "addReward", "가격 = 100000", "ACTIVE") { addRw(Role.PARENT, "자전거", 100_000) })
        add(Case("RW-06", "addReward", "가격 = 100001", "예외") { addRw(Role.PARENT, "자전거", 100_001) })

        fun redeem(s: FamilyState, key: String = "k1") = FamilyCommands.requestRedemption(s, "rw", key, t0)
        add(Case("RD-01", "requestRedemption", "없는 보상 ID", "예외") { err { same(fresh(), FamilyCommands.requestRedemption(fresh(), "x", "k1", t0)) } })
        add(Case("RD-02", "requestRedemption", "내린(RETIRED) 보상", "예외") { err { same(fresh(), redeem(bal(withReward(150, RewardStatus.RETIRED), 999))) } })
        add(Case("RD-03", "requestRedemption", "잔액 149, 가격 150", "예외") { err { same(fresh(), redeem(bal(withReward(150), 149))) } })
        add(Case("RD-04", "requestRedemption", "잔액 150, 가격 150 (경계)", "잔액 0, REQUESTED") {
            val r = redeem(bal(withReward(150), 150)); "잔액 ${b(r)}, ${r.exchanges.single().status}" })
        add(Case("RD-05", "requestRedemption", "같은 신청 키 두 번", "변경 없음") { val s = redeem(bal(withReward(150), 300)); same(s, redeem(s)) })
        add(Case("RD-06", "requestRedemption", "차감 키만 이미 있음 (교환 기록 없음)", "변경 없음") {
            val s = FamilyCommands.postOnce(bal(withReward(150), 300), TokenTransaction("rd-k1-debit", TxType.DEMO_ADJUST, 0, "x", t0))
            same(s, redeem(s)) })
        val requested = { redeem(bal(withReward(150), 200)) }
        add(Case("RP-01", "reportProvided", "없는 교환 ID", "예외") { err { same(fresh(), FamilyCommands.reportProvided(fresh(), "x", t0)) } })
        add(Case("RP-02", "reportProvided", "신청 → 제공함", "DELIVERED, 잔액 50") {
            val r = FamilyCommands.reportProvided(requested(), "rd-k1", t0); "${r.exchanges.single().status}, 잔액 ${b(r)}" })
        add(Case("RP-03", "reportProvided", "제공함 두 번", "변경 없음") {
            val r = FamilyCommands.reportProvided(requested(), "rd-k1", t0); same(r, FamilyCommands.reportProvided(r, "rd-k1", t0)) })
        add(Case("CR-01", "confirmReceipt", "없는 교환 ID", "예외") { err { same(fresh(), FamilyCommands.confirmReceipt(fresh(), "x", t0)) } })
        add(Case("CR-02", "confirmReceipt", "제공 전(REQUESTED)에 수령 확인", "예외") { err { same(fresh(), FamilyCommands.confirmReceipt(requested(), "rd-k1", t0)) } })
        add(Case("CR-03", "confirmReceipt", "제공함 → 수령 확인", "RECEIVED") {
            FamilyCommands.confirmReceipt(FamilyCommands.reportProvided(requested(), "rd-k1", t0), "rd-k1", t0).exchanges.single().status.toString() })
        add(Case("CR-04", "confirmReceipt", "수령 확인 두 번", "변경 없음") {
            val r = FamilyCommands.confirmReceipt(FamilyCommands.reportProvided(requested(), "rd-k1", t0), "rd-k1", t0)
            same(r, FamilyCommands.confirmReceipt(r, "rd-k1", t0)) })
        add(Case("RF-01", "refuseRedemption", "없는 교환 ID", "예외") { err { same(fresh(), FamilyCommands.refuseRedemption(fresh(), "x", t0)) } })
        add(Case("RF-02", "refuseRedemption", "신청 → 거부", "잔액 200, REFUSED, 차감·환불 거래 둘 다 있음") {
            val r = FamilyCommands.refuseRedemption(requested(), "rd-k1", t0); val ex = r.exchanges.single()
            val both = FamilyCommands.isKeyUsed(r, ex.debitTxId) && FamilyCommands.isKeyUsed(r, ex.refundTxId ?: "-")
            "잔액 ${b(r)}, ${ex.status}, " + if (both) "차감·환불 거래 둘 다 있음" else "거래 빠짐" })
        add(Case("RF-03", "refuseRedemption", "거부 두 번", "변경 없음") {
            val r = FamilyCommands.refuseRedemption(requested(), "rd-k1", t0); same(r, FamilyCommands.refuseRedemption(r, "rd-k1", t0)) })
        add(Case("RF-04", "refuseRedemption", "제공함 뒤에 거부", "변경 없음") {
            val r = FamilyCommands.reportProvided(requested(), "rd-k1", t0); same(r, FamilyCommands.refuseRedemption(r, "rd-k1", t0)) })

        // U15. 약속 — signCurrentAgreement · setupAgreement · proposeAgreement · validate · signProposal
        add(Case("SC-01", "signCurrentAgreement", "부모 → 자녀 차례로 서명", "양쪽 서명 완료") { if (signed().agreement.fullySigned) "양쪽 서명 완료" else "미완료" })
        add(Case("SC-02", "signCurrentAgreement", "이미 서명한 부모가 다시 서명", "변경 없음") {
            val s = FamilyCommands.signCurrentAgreement(fresh(), Role.PARENT, null, t0); same(s, FamilyCommands.signCurrentAgreement(s, Role.PARENT, null, t0 + 1)) })

        add(Case("SU-01", "setupAgreement", "양쪽 서명 끝난 약속", "예외") { err { same(fresh(), FamilyCommands.setupAgreement(signed(), signed().agreement.copy(dailyBaseTokens = 90))) } })
        add(Case("SU-02", "setupAgreement", "바뀐 내용 없음", "변경 없음") { val s = fresh(); same(s, FamilyCommands.setupAgreement(s, s.agreement)) })
        add(Case("SU-03", "setupAgreement", "부모만 서명한 뒤 기본 90으로 수정", "기본 90, 서명 0개") {
            val s = FamilyCommands.signCurrentAgreement(fresh(), Role.PARENT, null, t0)
            val r = FamilyCommands.setupAgreement(s, s.agreement.copy(dailyBaseTokens = 90)); "기본 ${r.agreement.dailyBaseTokens}, 서명 ${r.agreement.signatures.size}개" })

        fun propose(s: FamilyState, change: (AgreementVersion) -> AgreementVersion) =
            err { FamilyCommands.proposeAgreement(s, Role.CHILD, change(s.agreement), null, t0); "정상" }
        add(Case("PA-01", "proposeAgreement", "첫 약속 서명 전", "예외") { propose(fresh()) { it.copy(dailyBaseTokens = 90) } })
        add(Case("PA-02", "proposeAgreement", "대기 중 제안이 이미 있음", "예외") {
            val s = FamilyCommands.proposeAgreement(signed(), Role.CHILD, signed().agreement.copy(dailyBaseTokens = 90), null, t0)
            propose(s) { it.copy(dailyBaseTokens = 30) } })
        add(Case("PA-03", "proposeAgreement", "바뀐 내용 없음", "예외") { propose(signed()) { it } })
        add(Case("PA-04", "proposeAgreement", "기본 90으로 제안", "대기 v2, 제안자 서명 1개") {
            val r = FamilyCommands.proposeAgreement(signed(), Role.CHILD, signed().agreement.copy(dailyBaseTokens = 90), null, t0)
            "대기 v${r.pendingRequest!!.version}, 제안자 서명 ${r.pendingRequest!!.records.size}개" })

        fun app(m: Double): (AgreementVersion) -> AgreementVersion = { v -> v.copy(appRules = v.appRules.map { r -> if (r.packageName == yt) r.copy(multiplier = m) else r }) }
        fun slot(m: Double): (AgreementVersion) -> AgreementVersion = { v -> v.copy(timeSlots = v.timeSlots.map { if (it.id == "night") it.copy(multiplier = m) else it }) }
        add(Case("VA-01", "validate", "하루 기본 = -1", "예외") { propose(signed()) { it.copy(dailyBaseTokens = -1) } })
        add(Case("VA-02", "validate", "하루 기본 = 0", "정상") { propose(signed()) { it.copy(dailyBaseTokens = 0) } })
        add(Case("VA-03", "validate", "하루 기본 = 1000", "정상") { propose(signed()) { it.copy(dailyBaseTokens = 1000) } })
        add(Case("VA-04", "validate", "하루 기본 = 1001", "예외") { propose(signed()) { it.copy(dailyBaseTokens = 1001) } })
        add(Case("VA-05", "validate", "공부 환산율 = 0", "예외") { propose(signed()) { it.copy(studyRewardRate = 0.0) } })
        add(Case("VA-06", "validate", "앱 배수 = -1", "예외") { propose(signed(), app(-1.0)) })
        add(Case("VA-07", "validate", "앱 배수 = 0 (무료)", "정상") { propose(signed(), app(0.0)) })
        add(Case("VA-08", "validate", "앱 배수 = 3", "정상") { propose(signed(), app(3.0)) })
        add(Case("VA-09", "validate", "앱 배수 = 3.5", "예외") { propose(signed(), app(3.5)) })
        add(Case("VA-10", "validate", "앱 배수 = 4", "예외") { propose(signed(), app(4.0)) })
        add(Case("VA-11", "validate", "시간대 배수 = 0", "예외") { propose(signed(), slot(0.0)) })
        add(Case("VA-12", "validate", "시간대 배수 = 1.5", "예외") { propose(signed(), slot(1.5)) })
        add(Case("VA-13", "validate", "시간대 배수 = 3", "정상") { propose(signed(), slot(3.0)) })

        val proposed = { FamilyCommands.proposeAgreement(signed(), Role.CHILD, signed().agreement.copy(dailyBaseTokens = 90), null, t0) }
        add(Case("SP-01", "signProposal", "대기 중 제안 없음", "예외") { err { same(fresh(), FamilyCommands.signProposal(signed(), Role.PARENT, null, t0)) } })
        add(Case("SP-02", "signProposal", "요청 ID가 다름", "예외") { err { same(fresh(), FamilyCommands.signProposal(proposed(), Role.PARENT, null, t0, requestId = "wrong")) } })
        add(Case("SP-03", "signProposal", "버전이 다름 (v5)", "예외") { err { same(fresh(), FamilyCommands.signProposal(proposed(), Role.PARENT, null, t0, version = 5)) } })
        add(Case("SP-04", "signProposal", "제안자(자녀)가 다시 서명", "변경 없음") { val s = proposed(); same(s, FamilyCommands.signProposal(s, Role.CHILD, null, t0)) })
        add(Case("SP-05", "signProposal", "상대(부모) 서명 → 양쪽 완료", "v2, 기본 90, 이전 v1 보존, 대기 없음") {
            val s = proposed(); val r = FamilyCommands.signProposal(s, Role.PARENT, null, t0 + 1, s.pendingRequest!!.id, 2)
            "v${r.agreement.version}, 기본 ${r.agreement.dailyBaseTokens}, 이전 v${r.agreementHistory.last().version} 보존, " + if (r.pendingRequest == null) "대기 없음" else "대기 있음" })

        // U16. 관리 기기 — registerDevice · reportPermission · reportApps · recordDeviceCommand
        val apps = listOf(DeviceApp(yt, "유튜브"), DeviceApp(kakao, "카카오톡"), DeviceApp("com.other", "기타 앱"))
        fun report(s: FamilyState, id: String, u: Boolean, ac: Boolean, o: Boolean, list: List<DeviceApp> = apps) =
            FamilyCommands.reportPermission(s, id, u, ac, o, list, t0)
        add(Case("DV-01", "registerDevice", "기기 없음", "PENDING") { FamilyCommands.registerDevice(fresh(), t0).device!!.status.toString() })
        add(Case("DV-02", "registerDevice", "이미 대기 중", "변경 없음") { val s = FamilyCommands.registerDevice(fresh(), t0); same(s, FamilyCommands.registerDevice(s, t0)) })
        add(Case("DV-03", "registerDevice", "이미 활성", "변경 없음") {
            val s = report(FamilyCommands.registerDevice(fresh(), t0), "d1", true, true, true); same(s, FamilyCommands.registerDevice(s, t0)) })
        add(Case("PM-01", "reportPermission", "부모가 등록을 시작하지 않음", "예외") { err { same(fresh(), report(fresh(), "d1", true, true, true)) } })
        add(Case("PM-02", "reportPermission", "권한 2개만 허용 (오버레이 거부)", "PENDING") { report(FamilyCommands.registerDevice(fresh(), t0), "d1", true, true, false).device!!.status.toString() })
        add(Case("PM-03", "reportPermission", "권한 3개 모두 허용", "ACTIVE, 앱 3개") {
            val r = report(FamilyCommands.registerDevice(fresh(), t0), "d1", true, true, true); "${r.device!!.status}, 앱 ${r.deviceApps.size}개" })
        add(Case("PM-04", "reportPermission", "다른 기기가 이미 활성", "예외") {
            val s = report(FamilyCommands.registerDevice(fresh(), t0), "d1", true, true, true); err { same(s, report(s, "d2", true, true, true)) } })
        add(Case("PM-05", "reportPermission", "앱 목록이 빈 채로 보고", "앱 3개 유지") {
            val s = report(FamilyCommands.registerDevice(fresh(), t0), "d1", true, true, false)
            "앱 ${report(s, "d1", true, true, true, emptyList()).deviceApps.size}개 유지" })
        add(Case("PM-06", "reportPermission", "같은 결과를 다시 보고", "변경 없음") {
            val s = report(FamilyCommands.registerDevice(fresh(), t0), "d1", true, true, true); same(s, report(s, "d1", true, true, true)) })
        add(Case("RA-01", "reportApps", "빈 앱 목록", "변경 없음") { val s = fresh(); same(s, FamilyCommands.reportApps(s, emptyList())) })
        add(Case("RA-02", "reportApps", "서명 전 약속, 깔린 앱 = 유튜브·카톡·기타", "약속 앱 2개, 서명 0개") {
            val s = FamilyCommands.signCurrentAgreement(fresh(), Role.PARENT, null, t0); val r = FamilyCommands.reportApps(s, apps)
            "약속 앱 ${r.agreement.appRules.size}개, 서명 ${r.agreement.signatures.size}개" })
        add(Case("RA-03", "reportApps", "서명 끝난 약속, 같은 앱 목록", "약속 앱 6개, 서명 2개") {
            val r = FamilyCommands.reportApps(signed(), apps); "약속 앱 ${r.agreement.appRules.size}개, 서명 ${r.agreement.signatures.size}개" })
        fun cmd(i: Int) = DeviceCommand("c$i", "d1", "BLOCK", OsResult.SUCCESS, t0 + i)
        add(Case("DC-01", "recordDeviceCommand", "같은 명령 ID 두 번", "변경 없음") { val s = FamilyCommands.recordDeviceCommand(fresh(), cmd(0)); same(s, FamilyCommands.recordDeviceCommand(s, cmd(0))) })
        add(Case("DC-02", "recordDeviceCommand", "명령 21건 기록", "20건, 가장 오래된 c0 빠짐") {
            var s = fresh(); repeat(21) { s = FamilyCommands.recordDeviceCommand(s, cmd(it)) }
            "${s.deviceCommands.size}건, 가장 오래된 c0 " + if (s.deviceCommands.none { it.id == "c0" }) "빠짐" else "남음" })

        // U17. 보관 — compactionPlan · applyCompaction (30일 지난 거래 50건 이상일 때만)
        val later = t0 + 40 * day
        fun oldGrants(n: Int): FamilyState { var s = fresh(); repeat(n) { s = FamilyCommands.grant(s, 1, "옛 지급", "old$it", t0) }; return FamilyCommands.grant(s, 7, "최근", "new", later) }
        add(Case("CP-01", "compactionPlan", "30일 지난 거래 49건", "계획 없음") { FamilyCommands.compactionPlan(oldGrants(49), later)?.let { "계획 ${it.archived.size}건" } ?: "계획 없음" })
        add(Case("CP-02", "compactionPlan", "30일 지난 거래 50건 (경계)", "계획 50건") { FamilyCommands.compactionPlan(oldGrants(50), later)?.let { "계획 ${it.archived.size}건" } ?: "계획 없음" })
        add(Case("CP-03", "applyCompaction", "50건 보관 후 원장", "거래 2건, 첫 거래 CARRY_OVER, 잔액 57 유지") {
            val s = oldGrants(50); val c = FamilyCommands.applyCompaction(s, FamilyCommands.compactionPlan(s, later)!!)
            "거래 ${c.transactions.size}건, 첫 거래 ${c.transactions.first().txType}, 잔액 ${b(c)} " + if (b(c) == b(s)) "유지" else "바뀜" })
        add(Case("CP-04", "applyCompaction", "같은 계획을 두 번 적용", "변경 없음") {
            val s = oldGrants(50); val p = FamilyCommands.compactionPlan(s, later)!!; val c = FamilyCommands.applyCompaction(s, p); same(c, FamilyCommands.applyCompaction(c, p)) })
        add(Case("CP-05", "applyCompaction", "계획 뒤 원장이 바뀜 (거래 1건 사라짐)", "변경 없음") {
            val s = oldGrants(50); val p = FamilyCommands.compactionPlan(s, later)!!; val s2 = s.copy(transactions = s.transactions.drop(1)); same(s2, FamilyCommands.applyCompaction(s2, p)) })

        // U18. UsageMeter — tick(나감 신호) · tokensOf(반올림) · drain
        add(Case("UM-01", "UsageMeter.tokensOf", "cost = 0.49", "0") { UsageMeter.tokensOf(0.49).toString() })
        add(Case("UM-02", "UsageMeter.tokensOf", "cost = 0.5 (경계)", "1") { UsageMeter.tokensOf(0.5).toString() })
        add(Case("UM-03", "UsageMeter.tokensOf", "cost = 1.49", "1") { UsageMeter.tokensOf(1.49).toString() })
        add(Case("UM-04", "UsageMeter.tokensOf", "cost = -0.6 (이월 음수)", "0") { UsageMeter.tokensOf(-0.6).toString() })
        add(Case("UM-05", "UsageMeter.tick", "처음부터 앱 없음(null)", "false") { UsageMeter().tick(null, null, 0.0, t0).toString() })
        add(Case("UM-06", "UsageMeter.tick", "유튜브 → 유튜브", "false") { val m = UsageMeter(); m.tick(yt, "유튜브", 2.0, t0); m.tick(yt, "유튜브", 2.0, t0 + 1000).toString() })
        add(Case("UM-07", "UsageMeter.tick", "유튜브 → 나감(null)", "true") { val m = UsageMeter(); m.tick(yt, "유튜브", 2.0, t0); m.tick(null, null, 0.0, t0 + 1000).toString() })
        add(Case("UM-08", "UsageMeter.tick", "유튜브 → 카톡 (갈아탐)", "true") { val m = UsageMeter(); m.tick(yt, "유튜브", 2.0, t0); m.tick(kakao, "카카오톡", 1.0, t0 + 1000).toString() })
        add(Case("UM-09", "UsageMeter.tick", "무료 앱(분당 0) 60초", "쌓인 값 0.0") { val m = UsageMeter(); repeat(60) { m.tick(duo, "듀오링고", 0.0, t0 + it * 1000L) }; "쌓인 값 ${m.pendingCost()}" })
        add(Case("UM-10", "UsageMeter.drain", "분당 2토큰 앱 20초 후 정산", "배치 1건, 1토큰, 남은 정수 0") {
            val m = UsageMeter(); repeat(20) { m.tick(yt, "유튜브", 2.0, t0 + it * 1000L) }
            val out = m.drain("d1", t0 + 20_000); "배치 ${out.size}건, ${out.single().tokensRequested}토큰, 남은 정수 ${m.pendingTokens()}" })
        add(Case("UM-11", "UsageMeter.drain", "쌓인 것 없음", "배치 0건") { "배치 ${UsageMeter().drain("d1", t0).size}건" })

        // U19. Josa — 받침 판정 분기 (한글 받침 있음 / 없음 / 한글 아님 / 빈 문자열)
        add(Case("JS-01", "Josa.call", "하윤 (받침 있음)", "하윤이") { Josa.call("하윤") })
        add(Case("JS-02", "Josa.call", "지우 (받침 없음)", "지우") { Josa.call("지우") })
        add(Case("JS-03", "Josa.call", "Kim (한글 아님)", "Kim") { Josa.call("Kim") })
        add(Case("JS-04", "Josa.call", "빈 문자열", "(빈 문자열)") { Josa.call("").ifEmpty { "(빈 문자열)" } })
        add(Case("JS-05", "Josa.hey", "하윤 / 지우", "하윤아 / 지우야") { Josa.hey("하윤") + " / " + Josa.hey("지우") })
        add(Case("JS-06", "Josa.pick", "엄마·선생님 + 이/가", "엄마가 / 선생님이") { Josa.pick("엄마", "이", "가") + " / " + Josa.pick("선생님", "이", "가") })

        // U20. «control» 서비스 — 서비스 안의 분기 (메모리 저장소 + 가짜 어댑터)
        fun store(s: FamilyState = fresh()) = MemStore(s)
        add(Case("SV-01", "UsageService.receiveBatch", "배치 0개, 잔액 0", "잔액 0, 경고 false, 차단 true") {
            val r = runBlocking { UsageService(TokenLedger(store())).receiveBatch(emptyList()) }; "잔액 ${r.balance}, 경고 ${r.warn}, 차단 ${r.block}" })
        add(Case("SV-02", "UsageService.receiveBatch", "잔액 5, 요청 2", "잔액 3, 경고 true, 차단 false") {
            val r = runBlocking { UsageService(TokenLedger(store(bal(fresh(), 5)))).receiveBatch(listOf(batch("u1", 2))) }; "잔액 ${r.balance}, 경고 ${r.warn}, 차단 ${r.block}" })
        add(Case("SV-03", "UsageService.receiveBatch", "잔액 6, 요청 2", "잔액 4, 경고 false, 차단 false") {
            val r = runBlocking { UsageService(TokenLedger(store(bal(fresh(), 6)))).receiveBatch(listOf(batch("u1", 2))) }; "잔액 ${r.balance}, 경고 ${r.warn}, 차단 ${r.block}" })
        add(Case("SV-04", "TokenGrantService.grant", "같은 키로 두 번", "잔액 10, 알림 1건") {
            val st = store(); val p = PushLog(); val svc = TokenGrantService(TokenLedger(st), p)
            runBlocking { svc.grant(10, "칭찬", "g1"); svc.grant(10, "칭찬", "g1") }; "잔액 ${b(st.state.value!!)}, 알림 ${p.sent.size}건" })
        add(Case("SV-05", "TokenGrantService.grant", "저장소 시각 = t0 + 5분", "거래 시각 = 저장소 시각") {
            val st = store(); st.clockNow = t0 + 300_000; runBlocking { TokenGrantService(TokenLedger(st), PushLog()).grant(5, "칭찬", "g1") }
            if (st.state.value!!.transactions.last().createdAt == t0 + 300_000) "거래 시각 = 저장소 시각" else "다름" })
        add(Case("SV-06", "RewardService.requestRedemption", "같은 키로 두 번", "잔액 50, 알림 1건") {
            val st = store(bal(withReward(150), 200)); val p = PushLog(); val svc = RewardService(TokenLedger(st), p)
            runBlocking { svc.requestRedemption("rw", "k1"); svc.requestRedemption("rw", "k1") }; "잔액 ${b(st.state.value!!)}, 알림 ${p.sent.size}건" })
        add(Case("SV-07", "DeviceControlService.requestBlock", "어댑터가 예외를 던짐", "FAILED, 기록 FAILED") {
            val st = store(); val r = runBlocking { DeviceControlService(TokenLedger(st), brokenCollector).requestBlock("d1", yt) }
            "$r, 기록 ${st.state.value!!.deviceCommands.lastOrNull()?.osResult}" })
        add(Case("SV-08", "SubscriptionService.purchase", "결제 검증 실패", "null, 플랜 TRIAL 유지") {
            val st = store(); val r = runBlocking { SubscriptionService(TokenLedger(st), declinedPayment).purchase(Plan.PAID) }
            "${r ?: "null"}, 플랜 ${st.state.value!!.subscription.plan} 유지" })
        add(Case("SV-09", "PolicyService → ApprovalService", "부모 제안 → 자녀 승인", "v2 적용, 알림 3건") {
            val st = store(signed()); val p = PushLog(); val ledger = TokenLedger(st)
            runBlocking {
                val s = PolicyService(ledger, p).proposeRule(Role.PARENT, st.state.value!!.agreement.copy(dailyBaseTokens = 90), null)
                ApprovalService(ledger, p).approve(s.pendingRequest!!.id, 2, Role.CHILD, null)
            }
            "v${st.state.value!!.agreement.version} 적용, 알림 ${p.sent.size}건" })
        add(Case("SV-10", "UsageQueryService.getParentSummary", "부모 요약 필드", "balance, days, todayTokens, todayMinutes") {
            ParentUsageSummary::class.java.declaredFields.map { it.name }.filterNot { it.startsWith("$") }.joinToString(", ") })
    }

    // ───────────────────────── 실행 ─────────────────────────

    fun runAll(filter: (Case) -> Boolean = { true }): List<Result> =
        cases.filter(filter).map { c ->
            val actual = try { c.run() } catch (e: Throwable) { "오류: ${e::class.simpleName} ${e.message}" }
            Result(c, actual)
        }

    private fun check(vararg prefixes: String) {
        val rs = runAll { c -> prefixes.any { c.id.startsWith("$it-") } }
        rs.forEach { r ->
            println("%-6s | %-34s | %-36s | 기대: %-32s | 실제: %-32s | %s".format(
                r.case.id, r.case.unit, r.case.input, r.case.expected, r.actual, if (r.pass) "PASS" else "FAIL"))
        }
        val failed = rs.filterNot { it.pass }
        assertTrue("실패: " + failed.joinToString { "${it.case.id}(실제 ${it.actual})" }, failed.isEmpty())
    }

    @Test fun U01_잔액_경고_차단() = check("LB")
    @Test fun U02_선지급_보상_계산() = check("AV")
    @Test fun U03_시간대() = check("TS")
    @Test fun U04_배수() = check("MU")
    @Test fun U05_구독_AI_자격() = check("SB")
    @Test fun U06_원장_postOnce_기본토큰() = check("PO", "DB")
    @Test fun U07_사용_차감() = check("RU")
    @Test fun U08_부모_지급() = check("GR")
    @Test fun U09_공부_제출() = check("SS")
    @Test fun U10_AI_결과() = check("AI")
    @Test fun U11_부모_결정() = check("PD")
    @Test fun U12_자동_지급() = check("AU")
    @Test fun U13_사진_교체() = check("RS")
    @Test fun U14_보상() = check("RW", "RD", "RP", "CR", "RF")
    @Test fun U15_약속() = check("SC", "SU", "PA", "VA", "SP")
    @Test fun U16_관리_기기() = check("DV", "PM", "RA", "DC")
    @Test fun U17_보관() = check("CP")
    @Test fun U18_사용량_계량기() = check("UM")
    @Test fun U19_조사() = check("JS")
    @Test fun U20_서비스() = check("SV")
}

/** JUnit 없이 드라이버만 돌려 전체 표를 보고 싶을 때 */
fun main() {
    val rs = WhiteBoxDriver().runAll()
    rs.forEach { println(listOf(it.case.id, it.case.unit, it.case.input, it.case.expected, it.actual, if (it.pass) "PASS" else "FAIL").joinToString("\t")) }
    println("합계 ${rs.size}건 · PASS ${rs.count { it.pass }} · FAIL ${rs.count { !it.pass }}")
}
