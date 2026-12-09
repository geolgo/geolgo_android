package com.geolgo.app.domain

import com.geolgo.app.service.HomeworkService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 걸고 — 도메인 화이트박스 드라이버 (main ea4d759 재실행판)
 * 원본 DomainWhiteBoxDriver(11-23 사본, com.gelgo)의 97 케이스를 현재 API로 옮기고,
 * UC-05 본시험 회귀 결함(D01·D02·D03·E04)과 잠금 시험 발견 사항을 같은 드라이버에 넣었다.
 * gap != null = 기준서와 다른 동작을 찾는 「결함 확인용」 케이스. 실패해도 빌드를 깨지 않고 「결함」으로 보고.
 */
class DomainWhiteBoxDriverMain {

    data class Case(val id: String, val unit: String, val input: String, val expected: String,
                    val gap: String? = null, val run: () -> String)

    data class Result(val case: Case, val actual: String) {
        val pass get() = case.expected == actual
        val verdict get() = when {
            pass && case.gap == null -> "PASS"
            !pass && case.gap == null -> "FAIL"
            !pass -> "결함"
            else -> "결함 해소"
        }
    }

    private val t0 = 1_795_000_000_000L
    private val day = TimeKeys.DAY_MS
    private val yt = "com.google.android.youtube"
    private val insta = "com.instagram.android"
    private val duo = "com.duolingo"

    private fun fresh(plan: Plan = Plan.TRIAL): FamilyState =
        FamilyCommands.setPlan(Defaults.newFamily("fam_wb", "엄마", "하윤", "123456", true, t0), plan, t0)
    private fun signed(): FamilyState {
        var s = FamilyCommands.signCurrentAgreement(fresh(), Role.PARENT, null, t0)
        s = FamilyCommands.signCurrentAgreement(s, Role.CHILD, null, t0); return s
    }
    private fun bal(s: FamilyState, n: Int) = FamilyCommands.demoAdjust(s, n - LedgerMath.balance(s), t0)
    private fun b(s: FamilyState) = LedgerMath.balance(s)
    private inline fun err(block: () -> String): String = try { block() } catch (e: DomainException) { "예외" }
    private fun same(a: FamilyState, c: FamilyState) = if (a === c) "변경 없음" else "변경됨"
    private fun advancePaid(m: Int) = FamilyCommands.applyAiResult(FamilyCommands.submitStudy(fresh(), "hw", "수학", m, true, t0), "hw", AiResult.PASS, t0)
    private fun parentReview(m: Int) = FamilyCommands.submitStudy(fresh(Plan.NONE), "hw", "수학", m, true, t0)
    private fun sub(s: FamilyState) = s.submissions.single { it.id == "hw" }
    private fun approve(s: FamilyState) = FamilyCommands.recordParentDecision(s, "hw", Decision.APPROVE, null, t0)
    private fun reject(s: FamilyState, r: String? = "다시 풀어") = FamilyCommands.recordParentDecision(s, "hw", Decision.REJECT, r, t0)

    // ── 서비스 계층용 메모리 저장소 (실패 주입) ──
    private inner class MemStore(init: FamilyState, var failWrites: Boolean = false) : IFamilyStore {
        private val m = Mutex()
        private val _s = MutableStateFlow<FamilyState?>(init)
        override val state: StateFlow<FamilyState?> = _s
        override val backendName = "mem"
        override val clock = IClock { t0 }
        override fun attach(familyId: String?) {}
        override suspend fun update(command: (FamilyState) -> FamilyState): FamilyState = m.withLock {
            val cur = _s.value!!; val next = command(cur)
            if (next !== cur && failWrites) throw IllegalStateException("commit failed")
            if (next === cur) cur else next.also { _s.value = it }
        }
        override suspend fun archiveTransactions(key: String, txs: List<TokenTransaction>) {}
        override suspend fun createFamily(parentName: String, childName: String, childLinked: Boolean) = _s.value!!
        override suspend fun findFamilyByInvite(code: String): String? = null
        override suspend fun putPhoto(submissionId: String, jpeg: ByteArray) {}
        override suspend fun getPhoto(submissionId: String): ByteArray? = byteArrayOf(1)
    }

    private val cases: List<Case> = buildList {
        // U1 TimeSlotRule.contains
        val dayS = TimeSlotRule("day", "낮", 6, 15, 1.0); val night = TimeSlotRule("night", "밤", 22, 6, 2.0)
        listOf(Triple("TS-01", 5, "false"), Triple("TS-02", 6, "true"), Triple("TS-03", 14, "true"), Triple("TS-04", 15, "false"))
            .forEach { (id, h, e) -> add(Case(id, "TimeSlotRule.contains", "낮(6~15), hour=$h", e) { dayS.contains(h).toString() }) }
        listOf(Triple("TS-05", 21, "false"), Triple("TS-06", 22, "true"), Triple("TS-07", 0, "true"), Triple("TS-08", 5, "true"), Triple("TS-09", 6, "false"))
            .forEach { (id, h, e) -> add(Case(id, "TimeSlotRule.contains", "밤(22~6), hour=$h", e) { night.contains(h).toString() }) }

        // U2 costPerMinute
        val a = fresh().agreement
        add(Case("CPM-01", "costPerMinute", "유튜브(×2), 10시", "2.0") { LedgerMath.costPerMinute(a, yt, 10).toString() })
        add(Case("CPM-02", "costPerMinute", "유튜브(×2), 23시", "4.0") { LedgerMath.costPerMinute(a, yt, 23).toString() })
        add(Case("CPM-03", "costPerMinute", "인스타(×3), 23시", "6.0") { LedgerMath.costPerMinute(a, insta, 23).toString() })
        add(Case("CPM-04", "costPerMinute", "듀오링고(×0), 23시", "0.0") { LedgerMath.costPerMinute(a, duo, 23).toString() })
        add(Case("CPM-05", "costPerMinute", "약속에 없는 앱", "0.0") { LedgerMath.costPerMinute(a, "com.unknown", 10).toString() })
        add(Case("CPM-06", "costPerMinute", "pkg = null", "0.0") { LedgerMath.costPerMinute(a, null, 10).toString() })

        // U3 studyReward
        add(Case("SR-01", "studyReward", "41분, 1.0", "41") { LedgerMath.studyReward(41, 1.0).toString() })
        add(Case("SR-02", "studyReward", "41분, 0.5", "20") { LedgerMath.studyReward(41, 0.5).toString() })
        add(Case("SR-03", "studyReward", "1분, 0.5", "0") { LedgerMath.studyReward(1, 0.5).toString() })
        add(Case("SR-04", "studyReward", "30분, 2.0", "60") { LedgerMath.studyReward(30, 2.0).toString() })

        // U4 Subscription.llmLeft
        val until = t0 + 10 * day; val wk = TimeKeys.weekKey(t0)
        add(Case("SUB-01", "llmLeft", "PAID", "${Int.MAX_VALUE}") { Subscription(Plan.PAID).llmLeft(t0).toString() })
        add(Case("SUB-02", "llmLeft", "TRIAL 0회", "3") { Subscription(Plan.TRIAL, until).llmLeft(t0).toString() })
        add(Case("SUB-03", "llmLeft", "TRIAL 3회", "0") { Subscription(Plan.TRIAL, until, wk, 3).llmLeft(t0).toString() })
        add(Case("SUB-04", "llmLeft", "now = trialUntil", "3") { Subscription(Plan.TRIAL, t0).llmLeft(t0).toString() })
        add(Case("SUB-05", "llmLeft", "now = trialUntil+1ms", "0") { Subscription(Plan.TRIAL, t0).llmLeft(t0 + 1).toString() })
        add(Case("SUB-06", "llmLeft", "NONE", "0") { Subscription(Plan.NONE, until).llmLeft(t0).toString() })
        add(Case("SUB-07", "llmLeft", "지난주 3회 → 이번 주", "3") { Subscription(Plan.TRIAL, until + 7 * day, wk, 3).llmLeft(t0 + 7 * day).toString() })

        // U5 grantDailyBase
        add(Case("DB-01", "grantDailyBase", "기본 60, 오늘 처음", "잔액 60") { "잔액 " + b(FamilyCommands.grantDailyBase(fresh(), t0)) })
        add(Case("DB-02", "grantDailyBase", "같은 날 두 번째", "변경 없음") { val s = FamilyCommands.grantDailyBase(fresh(), t0); same(s, FamilyCommands.grantDailyBase(s, t0 + 1000)) })
        add(Case("DB-03", "grantDailyBase", "기본 0", "변경 없음") { val s = fresh().let { it.copy(agreement = it.agreement.copy(dailyBaseTokens = 0)) }; same(s, FamilyCommands.grantDailyBase(s, t0)) })
        add(Case("DB-04", "grantDailyBase", "다음 날", "잔액 120") { "잔액 " + b(FamilyCommands.grantDailyBase(FamilyCommands.grantDailyBase(fresh(), t0), t0 + day)) })

        // U6 recordUsage
        fun batch(id: String, req: Int) = FamilyCommands.UsageBatch(id, yt, "유튜브", t0, t0 + 60_000, 60, req)
        add(Case("RU-01", "recordUsage", "잔액 5, 요청 2", "잔액 3, 차감 2") { val r = FamilyCommands.recordUsage(bal(fresh(), 5), batch("u1", 2)); "잔액 ${b(r)}, 차감 ${r.usage.last().tokens}" })
        add(Case("RU-02", "recordUsage", "같은 배치 재전송", "변경 없음") { val s = FamilyCommands.recordUsage(bal(fresh(), 5), batch("u1", 2)); same(s, FamilyCommands.recordUsage(s, batch("u1", 2))) })
        add(Case("RU-03", "recordUsage", "잔액 3, 요청 10", "잔액 0, 차감 3") { val r = FamilyCommands.recordUsage(bal(fresh(), 3), batch("u1", 10)); "잔액 ${b(r)}, 차감 ${r.usage.last().tokens}" })
        add(Case("RU-04", "recordUsage", "잔액 0, 요청 2", "잔액 0, 기록 1건, 거래 없음") { val s = bal(fresh(), 0); val r = FamilyCommands.recordUsage(s, batch("u1", 2)); "잔액 ${b(r)}, 기록 ${r.usage.size}건, " + if (r.transactions.size == s.transactions.size) "거래 없음" else "거래 생김" })
        add(Case("RU-05", "recordUsage", "잔액 -5, 요청 2", "잔액 -5") { "잔액 " + b(FamilyCommands.recordUsage(bal(fresh(), -5), batch("u1", 2))) })
        add(Case("RU-06", "recordUsage", "잔액 5, 요청 -3", "잔액 5") { "잔액 " + b(FamilyCommands.recordUsage(bal(fresh(), 5), batch("u1", -3))) })

        // U7 grant (구 grantBonus) — 사유 · 멱등 키 추가 (S-2)
        fun g(amount: Int, reason: String = "칭찬", key: String = "k1", s: FamilyState = fresh()) = err { "잔액 " + b(FamilyCommands.grant(s, amount, reason, key, t0)) }
        add(Case("GB-01", "grant", "amount = 0", "예외") { g(0) })
        add(Case("GB-02", "grant", "amount = 1", "잔액 1") { g(1) })
        add(Case("GB-03", "grant", "amount = 1000", "잔액 1000") { g(1000) })
        add(Case("GB-04", "grant", "amount = 1001", "예외") { g(1001) })
        add(Case("GB-05", "grant", "amount = -5", "예외") { g(-5) })
        add(Case("GB-06", "grant", "사유 공백", "예외", gap = "기준서 4-9: 사유 없으면 지급 불가 (S-2)") { g(10, "  ") })
        add(Case("GB-07", "grant", "같은 키 두 번", "잔액 10", gap = "기준서 4-10: 같은 키면 중복 지급 없음 (S-2)") {
            val s = FamilyCommands.grant(fresh(), 10, "칭찬", "k1", t0); "잔액 " + b(FamilyCommands.grant(s, 10, "칭찬", "k1", t0)) })

        // U8 submitStudy
        add(Case("SS-01", "submitStudy", "minutes = 0", "예외") { err { FamilyCommands.submitStudy(fresh(), "hw", "수학", 0, true, t0).submissions.size.toString() } })
        add(Case("SS-02", "submitStudy", "minutes = 1, TRIAL", "AI_CHECKING, T=1, AI사용 1") { val s = FamilyCommands.submitStudy(fresh(), "hw", "수학", 1, true, t0); "${sub(s).status}, T=${sub(s).reward}, AI사용 ${s.subscription.weeklyLLMCount}" })
        add(Case("SS-03", "submitStudy", "같은 ID 두 번", "변경 없음") { val s = FamilyCommands.submitStudy(fresh(), "hw", "수학", 10, true, t0); same(s, FamilyCommands.submitStudy(s, "hw", "수학", 10, true, t0)) })
        add(Case("SS-04", "submitStudy", "구독 NONE", "PARENT_REVIEW, PARENT") { val s = FamilyCommands.submitStudy(fresh(Plan.NONE), "hw", "수학", 10, true, t0); "${sub(s).status}, ${sub(s).reviewMode}" })
        add(Case("SS-05", "submitStudy", "TRIAL 4번째", "PARENT") { var s = fresh(); repeat(4) { i -> s = FamilyCommands.submitStudy(s, "h$i", "수학", 10, true, t0 + i) }; s.submissions.last().reviewMode.toString() })

        // U9 applyAiResult
        add(Case("AI-01", "applyAiResult", "없는 제출 ID", "변경 없음") { val s = fresh(); same(s, FamilyCommands.applyAiResult(s, "x", AiResult.PASS, t0)) })
        add(Case("AI-02", "applyAiResult", "PASS, T=41", "ADVANCE_PAID, A=21, 잔액 21, 자동지급 +24h") { val s = advancePaid(41); "${sub(s).status}, A=${sub(s).advancePaid}, 잔액 ${b(s)}, 자동지급 " + if (sub(s).autoPayDueAt == t0 + day) "+24h" else "${sub(s).autoPayDueAt}" })
        add(Case("AI-03", "applyAiResult", "PASS, T=1", "ADVANCE_PAID, A=1, 잔액 1") { val s = advancePaid(1); "${sub(s).status}, A=${sub(s).advancePaid}, 잔액 ${b(s)}" })
        add(Case("AI-04", "applyAiResult", "HOLD", "PARENT_REVIEW, 잔액 0") { val s = FamilyCommands.applyAiResult(FamilyCommands.submitStudy(fresh(), "hw", "수학", 30, true, t0), "hw", AiResult.HOLD, t0); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("AI-05", "applyAiResult", "선지급 후 PASS 재전달", "변경 없음") { val s = advancePaid(40); same(s, FamilyCommands.applyAiResult(s, "hw", AiResult.PASS, t0)) })

        // U10 승인 (recordParentDecision APPROVE)
        add(Case("AP-01", "recordParentDecision", "없는 제출 ID", "예외") { err { same(fresh(), FamilyCommands.recordParentDecision(fresh(), "x", Decision.APPROVE, null, t0)) } })
        add(Case("AP-02", "recordParentDecision", "승인 T=41, A=21", "APPROVED, 잔액 41") { val s = approve(advancePaid(41)); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("AP-03", "recordParentDecision", "이미 승인된 건", "변경 없음") { val s = approve(advancePaid(41)); err { same(s, approve(s)) } })
        add(Case("AP-04", "recordParentDecision", "부모 대기 T=30, A=0", "APPROVED, 잔액 30") { val s = approve(parentReview(30)); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("AP-05", "recordParentDecision", "T=0 (1분×0.5)", "APPROVED, 거래 없음") {
            val s0 = fresh(Plan.NONE).let { it.copy(agreement = it.agreement.copy(studyRewardRate = 0.5)) }
            val s1 = FamilyCommands.submitStudy(s0, "hw", "수학", 1, true, t0); val s = approve(s1)
            "${sub(s).status}, " + if (s.transactions.size == s1.transactions.size) "거래 없음" else "거래 생김" })
        add(Case("AP-06", "recordParentDecision", "AI 판독 중에 승인", "예외") { err { same(fresh(), approve(FamilyCommands.submitStudy(fresh(), "hw", "수학", 10, true, t0))) } })

        // U11 반려
        add(Case("RJ-01", "recordParentDecision", "없는 제출 ID 반려", "예외") { err { same(fresh(), FamilyCommands.recordParentDecision(fresh(), "x", Decision.REJECT, "x", t0)) } })
        add(Case("RJ-02", "recordParentDecision", "A=20, 잔액 20", "REJECTED, 잔액 0") { val s = reject(advancePaid(40)); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("RJ-03", "recordParentDecision", "A=0", "REJECTED, 잔액 0") { val s = reject(parentReview(30)); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("RJ-04", "recordParentDecision", "A=20, 잔액 5", "REJECTED, 잔액 -15", gap = "기준서 §2-4 · 4-6 / SM-07: 조건 없이 −A") { val s = reject(bal(advancePaid(40), 5)); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("RJ-05", "recordParentDecision", "이미 반려된 건", "변경 없음") { val s = reject(advancePaid(40)); err { same(s, reject(s)) } })
        add(Case("RJ-06", "recordParentDecision", "사유 없이 반려", "예외") { err { same(fresh(), reject(advancePaid(40), " ")) } })

        // U12 24시간 자동 지급
        add(Case("AA-01", "autoPayOnTimeout", "기한 − 1ms", "변경 없음") { val s = advancePaid(30); same(s, FamilyCommands.autoPayOnTimeout(s, "hw", t0 + day - 1)) })
        add(Case("AA-02", "autoPayOnTimeout", "기한 도달 T=30, A=15", "AUTO_APPROVED, 잔액 30") { val s = FamilyCommands.autoPayOnTimeout(advancePaid(30), "hw", t0 + day); "${sub(s).status}, 잔액 ${b(s)}" })
        add(Case("AA-03", "autoPayOnTimeout", "자동 지급 후 재실행", "변경 없음") { val s = FamilyCommands.autoPayOnTimeout(advancePaid(30), "hw", t0 + day); same(s, FamilyCommands.autoPayOnTimeout(s, "hw", t0 + 2 * day)) })
        add(Case("AA-04", "autoPayOnTimeout", "A=0 부모 대기 24h", "AUTO_APPROVED, 잔액 30", gap = "기준서 4-7 / D-168") { val s = FamilyCommands.autoPayOnTimeout(parentReview(30), "hw", t0 + day); "${sub(s).status}, 잔액 ${b(s)}" })

        // U13 보상 교환
        fun withReward(cost: Int, st: RewardStatus = RewardStatus.ACTIVE) = fresh().copy(rewards = listOf(RewardItem("rw", "영화", cost, "movie", st, Role.PARENT, t0)))
        fun req(s: FamilyState) = FamilyCommands.requestRedemption(s, "rw", "k1", t0)
        add(Case("EX-01", "requestRedemption", "없는 보상", "예외") { err { same(fresh(), FamilyCommands.requestRedemption(fresh(), "x", "k", t0)) } })
        add(Case("EX-02", "requestRedemption", "RETIRED 보상", "예외") { err { same(fresh(), req(bal(withReward(150, RewardStatus.RETIRED), 999))) } })
        add(Case("EX-03", "requestRedemption", "잔액 149, 가격 150", "예외") { err { same(fresh(), req(bal(withReward(150), 149))) } })
        add(Case("EX-04", "requestRedemption", "잔액 150 = 가격", "잔액 0, REQUESTED") { val r = req(bal(withReward(150), 150)); "잔액 ${b(r)}, ${r.exchanges.single().status}" })
        add(Case("EX-05", "requestRedemption", "같은 키 재신청", "변경 없음") { val r = req(bal(withReward(150), 400)); same(r, req(r)) })
        add(Case("EX-06", "refuseRedemption", "신청 후 거부", "잔액 200, REFUSED, 환불 거래 있음") { val r1 = req(bal(withReward(150), 200)); val r = FamilyCommands.refuseRedemption(r1, r1.exchanges.single().id, t0); val ex = r.exchanges.single(); "잔액 ${b(r)}, ${ex.status}, " + if (r.transactions.any { it.idempotencyKey == ex.refundTxId }) "환불 거래 있음" else "환불 거래 없음" })
        add(Case("EX-07", "refuseRedemption", "두 번 거부", "변경 없음") { val r1 = req(bal(withReward(150), 200)); val r = FamilyCommands.refuseRedemption(r1, r1.exchanges.single().id, t0); same(r, FamilyCommands.refuseRedemption(r, r.exchanges.single().id, t0)) })
        add(Case("EX-08", "reportProvided", "제공함", "DELIVERED, 잔액 50") { val r1 = req(bal(withReward(150), 200)); val r = FamilyCommands.reportProvided(r1, r1.exchanges.single().id, t0); "${r.exchanges.single().status}, 잔액 ${b(r)}" })
        add(Case("EX-09", "confirmReceipt", "제공 후 수령 확인", "RECEIVED", gap = "기준서 6-5 / UC-09: 자녀 수령 확인 (S-3)") { val r1 = req(bal(withReward(150), 200)); val id = r1.exchanges.single().id; err { FamilyCommands.confirmReceipt(FamilyCommands.reportProvided(r1, id, t0), id, t0).exchanges.single().status.toString() } })
        add(Case("EX-10", "confirmReceipt", "제공 전 수령 확인", "예외") { val r1 = req(bal(withReward(150), 200)); err { FamilyCommands.confirmReceipt(r1, r1.exchanges.single().id, t0).exchanges.single().status.toString() } })

        // U14 약속 합의 — 현재 규칙: 첫 약속은 양쪽 서명 후에만 재제안
        fun propose(s: FamilyState, change: (AgreementVersion) -> AgreementVersion) = err { FamilyCommands.proposeAgreement(s, Role.CHILD, change(s.agreement), null, t0); "정상" }
        add(Case("AG-00", "proposeAgreement", "서명 전 약속에 제안", "예외") { propose(fresh()) { it.copy(dailyBaseTokens = 90) } })
        add(Case("AG-01", "proposeAgreement", "바뀐 내용 없음", "예외") { propose(signed()) { it } })
        add(Case("AG-02", "proposeAgreement", "대기 제안 있음", "예외") { val s = FamilyCommands.proposeAgreement(signed(), Role.CHILD, signed().agreement.copy(dailyBaseTokens = 90), null, t0); propose(s) { it.copy(dailyBaseTokens = 30) } })
        add(Case("AG-03", "validate", "하루 기본 = -1", "예외") { propose(signed()) { it.copy(dailyBaseTokens = -1) } })
        add(Case("AG-04", "validate", "하루 기본 = 0", "정상") { propose(signed()) { it.copy(dailyBaseTokens = 0) } })
        add(Case("AG-05", "validate", "하루 기본 = 1000", "정상") { propose(signed()) { it.copy(dailyBaseTokens = 1000) } })
        add(Case("AG-06", "validate", "하루 기본 = 1001", "예외") { propose(signed()) { it.copy(dailyBaseTokens = 1001) } })
        add(Case("AG-07", "validate", "환산율 = 0", "예외") { propose(signed()) { it.copy(studyRewardRate = 0.0) } })
        add(Case("AG-08", "validate", "앱 배수 = -1", "예외") { propose(signed()) { a2 -> a2.copy(appRules = a2.appRules.map { r -> if (r.packageName == yt) r.copy(multiplier = -1.0) else r }) } })
        add(Case("AG-09", "validate", "시간대 배수 = 0", "예외") { propose(signed()) { a2 -> a2.copy(timeSlots = a2.timeSlots.map { it.copy(multiplier = 0.0) }) } })
        add(Case("AG-10", "validate", "앱 배수 = 3.5", "예외", gap = "기준서 1-2 / FR-AGR-03: 0·1·2·3배만") { propose(signed()) { a2 -> a2.copy(appRules = a2.appRules.map { r -> if (r.packageName == yt) r.copy(multiplier = 3.5) else r }) } })
        add(Case("AG-11", "signProposal", "대기 제안 없음", "예외") { err { same(signed(), FamilyCommands.signProposal(signed(), Role.PARENT, null, t0)) } })
        add(Case("AG-12", "signProposal", "제안자 재서명", "변경 없음") { val s = FamilyCommands.proposeAgreement(signed(), Role.CHILD, signed().agreement.copy(dailyBaseTokens = 90), null, t0); same(s, FamilyCommands.signProposal(s, Role.CHILD, null, t0)) })
        add(Case("AG-13", "signProposal", "상대 서명 → 완료", "v2, 기본 90, 이전 v1 보존, 대기 없음") {
            val s0 = FamilyCommands.proposeAgreement(signed(), Role.CHILD, signed().agreement.copy(dailyBaseTokens = 90), null, t0)
            val s = FamilyCommands.signProposal(s0, Role.PARENT, null, t0 + 1)
            "v${s.agreement.version}, 기본 ${s.agreement.dailyBaseTokens}, 이전 v${s.agreementHistory.last().version} 보존, " + if (s.pendingRequest == null) "대기 없음" else "대기 있음" })

        // U15 보관 (구 compact) — 문턱 50건
        fun oldTx(n: Int): FamilyState { var s = fresh(); repeat(n) { i -> s = FamilyCommands.grant(s, 1, "칭찬", "o$i", t0 + i) }; return FamilyCommands.grant(s, 7, "칭찬", "new", t0 + 40 * day) }
        add(Case("CP-01", "compactionPlan", "30일 지난 거래 0건", "계획 없음") { if (FamilyCommands.compactionPlan(FamilyCommands.grant(fresh(), 1, "칭찬", "n", t0), t0 + day) == null) "계획 없음" else "계획 있음" })
        add(Case("CP-02", "compactionPlan", "49건 (경계)", "계획 없음") { if (FamilyCommands.compactionPlan(oldTx(49), t0 + 40 * day) == null) "계획 없음" else "계획 있음" })
        add(Case("CP-03", "applyCompaction", "50건 + 최근 1건", "거래 2건, 첫 거래 CARRY_OVER, 잔액 57 유지") {
            val s = oldTx(50); val c = FamilyCommands.applyCompaction(s, FamilyCommands.compactionPlan(s, t0 + 40 * day)!!)
            "거래 ${c.transactions.size}건, 첫 거래 ${c.transactions.first().txType}, 잔액 ${b(c)} " + if (b(c) == b(s)) "유지" else "바뀜" })

        // U16 addReward
        fun addRw(by: Role, name: String, cost: Int) = err { FamilyCommands.addReward(fresh(), by, name, cost, "gift", t0).rewards.last().status.toString() }
        add(Case("AR-01", "addReward", "이름 공백", "예외") { addRw(Role.PARENT, "  ", 100) })
        add(Case("AR-02", "addReward", "가격 0", "예외") { addRw(Role.PARENT, "자전거", 0) })
        add(Case("AR-03", "addReward", "가격 1", "ACTIVE") { addRw(Role.PARENT, "자전거", 1) })
        add(Case("AR-04", "addReward", "가격 100000", "ACTIVE") { addRw(Role.PARENT, "자전거", 100_000) })
        add(Case("AR-05", "addReward", "가격 100001", "예외") { addRw(Role.PARENT, "자전거", 100_001) })
        add(Case("AR-06", "addReward", "자녀가 등록", "예외") { addRw(Role.CHILD, "레고", 500) })

        // U17 취약점 확인용 — UC-05 본시험 회귀 결함 · 잠금 시험 발견 사항을 main 에서 다시
        add(Case("VX-E04", "LedgerMath.advanceOf", "T = Int.MAX_VALUE", "1073741824", gap = "UC-05 본시험 E04: 극단값 오버플로") { LedgerMath.advanceOf(Int.MAX_VALUE).toString() })
        add(Case("VX-E04b", "submitStudy", "minutes = Int.MAX, 환산율 2.0", "예외", gap = "입력 상한 없음 → T 왜곡") {
            err { val s = FamilyCommands.submitStudy(fresh(Plan.NONE).let { it.copy(agreement = it.agreement.copy(studyRewardRate = 2.0)) }, "hw", "수학", Int.MAX_VALUE, true, t0); "T=${sub(s).reward}" } })
        add(Case("VX-SMS1", "ALWAYS_EXCLUDED", "삼성 메시지", "제외", gap = "FR-TOK-07: 기본 문자는 항상 가능") { if ("com.samsung.android.messaging" in Defaults.ALWAYS_EXCLUDED) "제외" else "감시 대상" })
        add(Case("VX-SMS2", "ALWAYS_EXCLUDED", "구글 메시지", "제외", gap = "FR-TOK-07: 기본 문자는 항상 가능") { if ("com.google.android.apps.messaging" in Defaults.ALWAYS_EXCLUDED) "제외" else "감시 대상" })
        add(Case("VX-D01", "AsyncJobWorker.review", "AI PASS · 저장 실패", "콜백 없음", gap = "UC-05 본시험 D01: 커밋 실패에도 PASS 콜백") {
            runBlocking {
                val store = MemStore(FamilyCommands.submitStudy(fresh(), "hw", "수학", 30, true, t0))
                store.failWrites = true
                val w = AsyncJobWorker(store, object : IVisionJudge { override suspend fun judge(image: ByteArray?, subject: String) = AiResult.PASS }, CoroutineScope(SupervisorJob() + Dispatchers.Default))
                var cb: AiResult? = null
                w.enqueue(AsyncJobWorker.WorkerJob.AiReview("hw", "수학")) { cb = it }
                w.runNext()
                val st = sub(store.state.value!!).status
                if (cb == null) "콜백 없음" else "콜백 $cb · 실제 상태 $st"
            } })
        add(Case("VX-D02", "HomeworkService.submitHomework", "완료된 제출 ID 재제출", "AI 호출 1회", gap = "UC-05 본시험 D02: 완료 건 AI 재호출") {
            runBlocking {
                val store = MemStore(fresh()); val ledger = TokenLedger(store)
                var calls = 0
                val w = AsyncJobWorker(store, object : IVisionJudge { override suspend fun judge(image: ByteArray?, subject: String): AiResult { calls++; return AiResult.PASS } }, CoroutineScope(SupervisorJob() + Dispatchers.Default))
                val hs = HomeworkService(ledger, w, IPushSender { _, _ -> })
                hs.submitHomework("hw", "수학", 30, true); w.runNext()
                hs.recordParentDecision("hw", Decision.APPROVE)
                hs.submitHomework("hw", "수학", 30, true)
                kotlinx.coroutines.withTimeoutOrNull(300) { w.runNext() }
                "AI 호출 ${calls}회"
            } })
        add(Case("VX-D03", "HomeworkService.recordParentDecision", "이미 승인된 건에 반려", "알림 0건", gap = "UC-05 본시험 D03: 무효 반려에도 알림") {
            runBlocking {
                val store = MemStore(advancePaid(30)); val ledger = TokenLedger(store)
                val sent = mutableListOf<String>()
                val hs = HomeworkService(ledger, null, IPushSender { _, m -> sent += m })
                hs.recordParentDecision("hw", Decision.APPROVE); sent.clear()
                hs.recordParentDecision("hw", Decision.REJECT, "다시")
                val st = sub(store.state.value!!).status
                if (sent.isEmpty()) "알림 0건" else "알림 ${sent.size}건(\"${sent[0]}\") · 실제 상태 $st"
            } })
    }

    fun runAll(filter: (Case) -> Boolean = { true }): List<Result> = cases.filter(filter).map { c ->
        Result(c, try { c.run() } catch (e: Throwable) { "오류: ${e::class.simpleName} ${e.message}" })
    }

    @Test fun all() {
        val rs = runAll()
        rs.forEach { println(listOf(it.case.id, it.case.unit, it.case.input, it.case.expected, it.actual, it.verdict, it.case.gap ?: "").joinToString("\t")) }
        println("합계 ${rs.size}건 · PASS ${rs.count { it.verdict == "PASS" }} · FAIL ${rs.count { it.verdict == "FAIL" }} · 결함 ${rs.count { it.verdict == "결함" }} · 결함 해소 ${rs.count { it.verdict == "결함 해소" }}")
        assertTrue(rs.none { it.verdict == "FAIL" })
    }
}
