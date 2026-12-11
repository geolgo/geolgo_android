package com.geolgo.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 도메인 규칙 단위 시험 — 앱구현 기준서 §3 수용 기준 번호를 시험 이름 앞에 붙였다.
 * Android 없이 JVM에서 돈다: ./gradlew test
 */
class FamilyCommandsTest {
    private val t0 = 1_795_000_000_000L // 고정 시각
    private val yt = "com.google.android.youtube"

    private fun fresh(plan: Plan = Plan.TRIAL): FamilyState =
        Defaults.newFamily("fam_test", "엄마", "하윤", "123456", true, t0).let {
            FamilyCommands.setPlan(it, plan, t0)
        }

    /** 첫 약속에 두 사람 모두 서명한 상태 — 이때부터 제안으로 바꿀 수 있다 */
    private fun signedFresh(): FamilyState =
        FamilyCommands.signCurrentAgreement(FamilyCommands.signCurrentAgreement(fresh(), Role.PARENT, null, t0), Role.CHILD, null, t0)

    private fun withBalance(s: FamilyState, n: Int) = FamilyCommands.demoSetBalance(s, n, t0)
    private fun bal(s: FamilyState) = LedgerMath.balance(s)

    private fun expectDomainError(block: () -> Unit) {
        try { block(); fail("DomainException 이 나야 함") } catch (_: DomainException) { }
    }

    private fun aiPassed(minutes: Int, plan: Plan = Plan.TRIAL): FamilyState {
        val s = FamilyCommands.submitStudy(fresh(plan), "hw1", "수학", minutes, true, t0)
        return FamilyCommands.applyAiResult(s, "hw1", AiResult.PASS, t0 + 3000)
    }

    // ───── 원장 불변식 ─────

    @Test fun 불변식_잔액칸_없이_거래합계() {
        var s = withBalance(fresh(), 10)
        s = FamilyCommands.grant(s, 5, "칭찬", "k1", t0)
        assertEquals(15, bal(s))
        assertEquals(s.transactions.sumOf { it.amount }, bal(s))
    }

    @Test fun 불변식_같은_키는_한번만() {
        val s = fresh()
        val tx = TokenTransaction("x", TxType.PARENT_GRANT, 10, "", t0, idempotencyKey = "same")
        val a = FamilyCommands.postOnce(s, tx)
        assertSame(a, FamilyCommands.postOnce(a, tx.copy(id = "y", amount = 99)))
        assertEquals(10, bal(a))
    }

    @Test fun 하루_기본_토큰은_하루에_한_번만() {
        var s = FamilyCommands.grantDailyBase(fresh(), t0)
        assertEquals(60, bal(s))
        assertSame(s, FamilyCommands.grantDailyBase(s, t0 + 1000))
        s = FamilyCommands.grantDailyBase(s, t0 + TimeKeys.DAY_MS)
        assertEquals(120, bal(s))
    }

    // ───── 기능 1 · 계획 합의 ─────

    @Test fun `1-1 1-6 한쪽만_서명하면_적용되지_않고_기존_약정_유지`() {
        var s = signedFresh()
        val draft = s.agreement.copy(dailyBaseTokens = 90)
        s = FamilyCommands.proposeAgreement(s, Role.CHILD, draft, null, t0)
        assertEquals(1, s.agreement.version)
        assertEquals(60, s.agreement.dailyBaseTokens)
        assertFalse(s.pendingRequest!!.isFullyApproved())
    }

    @Test fun `1-5 양쪽_서명하면_새_버전_이전_버전_불변`() {
        var s = signedFresh()
        val draft = s.agreement.copy(dailyBaseTokens = 90)
        expectDomainError { FamilyCommands.proposeAgreement(s, Role.CHILD, s.agreement, null, t0) } // 바뀐 것 없음
        s = FamilyCommands.proposeAgreement(s, Role.CHILD, draft, null, t0)
        expectDomainError { FamilyCommands.proposeAgreement(s, Role.PARENT, draft, null, t0) } // 대기 중 제안 있음
        val req = s.pendingRequest!!
        expectDomainError { FamilyCommands.signProposal(s, Role.PARENT, null, t0 + 1, req.id, req.version + 5) } // 낡은 버전
        s = FamilyCommands.signProposal(s, Role.PARENT, null, t0 + 1, req.id, req.version)
        assertNull(s.pendingRequest)
        assertEquals(2, s.agreement.version)
        assertEquals(90, s.agreement.dailyBaseTokens)
        assertTrue(s.agreement.fullySigned)
        assertEquals(60, s.agreementHistory.single().dailyBaseTokens) // 이전 버전 그대로
        assertEquals(64, s.agreement.signatures[0].signatureHash.length)
    }

    @Test fun 첫_약속은_제안_없이_바로_고치고_고치면_서명은_다시() {
        var s = FamilyCommands.signCurrentAgreement(fresh(), Role.CHILD, null, t0)
        expectDomainError { FamilyCommands.proposeAgreement(s, Role.PARENT, s.agreement.copy(dailyBaseTokens = 90), null, t0) }
        s = FamilyCommands.setupAgreement(s, s.agreement.copy(dailyBaseTokens = 90))
        assertNull(s.pendingRequest)
        assertEquals(1, s.agreement.version)
        assertEquals(90, s.agreement.dailyBaseTokens)
        assertNull(s.agreement.signedBy(Role.CHILD)) // 바뀐 내용에 다시 서명
        s = FamilyCommands.signCurrentAgreement(FamilyCommands.signCurrentAgreement(s, Role.PARENT, null, t0), Role.CHILD, null, t0)
        assertTrue(s.agreement.fullySigned)
        expectDomainError { FamilyCommands.setupAgreement(s, s.agreement.copy(dailyBaseTokens = 30)) }
    }

    @Test fun `1-2 앱_배수는_0_1_2_3만_3점5는_거부`() {
        val s = signedFresh()
        val bad = s.agreement.copy(appRules = s.agreement.appRules.map { if (it.packageName == yt) it.copy(multiplier = 3.5) else it })
        expectDomainError { FamilyCommands.proposeAgreement(s, Role.PARENT, bad, null, t0) }
        val ok = s.agreement.copy(appRules = s.agreement.appRules.map { if (it.packageName == yt) it.copy(multiplier = 3.0) else it })
        assertNotNull(FamilyCommands.proposeAgreement(s, Role.PARENT, ok, null, t0).pendingRequest)
    }

    @Test fun `1-3 1-4 기본값_취침_22시부터_6시_2배_공부_1분_1토큰`() {
        val a = fresh().agreement
        val night = a.timeSlots.first { it.multiplier == 2.0 }
        assertEquals(22, night.startHour); assertEquals(6, night.endHour)
        assertEquals(1.0, a.studyRewardRate, 0.0)
    }

    // ───── 기능 2 · 사용량 ─────

    @Test fun `5-1 밤_숏폼_10분은_40토큰_낮은_20토큰`() {
        val a = fresh().agreement // 유튜브 ×2
        assertEquals(2, a.getMultiplier(yt, 10))
        assertEquals(4, a.getMultiplier(yt, 23))
        assertEquals(20.0, LedgerMath.costPerMinute(a, yt, 10) * 10, 0.0)
        assertEquals(40.0, LedgerMath.costPerMinute(a, yt, 23) * 10, 0.0)
        assertEquals(0, a.getMultiplier("com.unknown.app", 23)) // 5-9 약속에 없는 앱은 관리 안 함
    }

    @Test fun `5-7 5-8 같은_묶음_3번_보내도_차감_1회_음수_잔액_없음`() {
        var s = withBalance(fresh(), 5)
        val b = FamilyCommands.UsageBatch("b-dev-1-yt", yt, "유튜브", t0, t0 + 60_000, 60, 2)
        repeat(3) { s = FamilyCommands.recordUsage(s, b) }
        assertEquals(3, bal(s))
        assertEquals(1, s.usage.size)
        s = FamilyCommands.recordUsage(s, b.copy(id = "b-dev-2-yt", tokensRequested = 10))
        assertEquals(0, bal(s)) // 일반 사용 차감으로 음수 없음
        assertEquals(3, s.usage.last().chargeTokens)
    }

    @Test fun `5-1b 경고는_1에서_3토큰_0이하면_차단`() {
        assertFalse(LedgerMath.isLow(4)); assertTrue(LedgerMath.isLow(3)); assertTrue(LedgerMath.isLow(1))
        assertFalse(LedgerMath.isLow(0)); assertTrue(LedgerMath.isBlocked(0)); assertTrue(LedgerMath.isBlocked(-5))
    }

    // ───── 기능 3 · 공부 인증 ─────

    @Test fun `3-1 3-4 T는_제출_시점에_고정되고_같은_제출은_1건`() {
        var s = FamilyCommands.submitStudy(signedFresh(), "hw1", "수학", 30, true, t0)
        assertSame(s, FamilyCommands.submitStudy(s, "hw1", "수학", 30, true, t0))
        val draft = s.agreement.copy(studyRewardRate = 2.0)
        s = FamilyCommands.proposeAgreement(s, Role.PARENT, draft, null, t0)
        s = FamilyCommands.signProposal(s, Role.CHILD, null, t0)
        assertEquals(2.0, s.agreement.studyRewardRate, 0.0)
        assertEquals(30, s.submissions.single().reward) // 약정이 바뀌어도 T 불변
    }

    // ───── 기능 4 · AI · 부모 확인 (SM-07) ─────

    @Test fun `4-1 4-3 AI_통과면_A는_T의_절반_올림_승인시_나머지`() {
        var s = aiPassed(31)
        assertEquals(16, bal(s)) // A = 16
        assertEquals(SubmissionStatus.ADVANCE_PAID, s.submissions[0].status)
        s = FamilyCommands.recordParentDecision(s, "hw1", Decision.APPROVE, null, t0 + 5000)
        assertEquals(31, bal(s)) // +15
        assertSame(s, FamilyCommands.recordParentDecision(s, "hw1", Decision.APPROVE, null, t0 + 6000)) // 두 번 승인 = 기존 결과
    }

    @Test fun `4-2 LLM_자격_없으면_A_0으로_부모_확인`() {
        val s = FamilyCommands.submitStudy(fresh(Plan.NONE), "a", "수학", 10, true, t0)
        val sub = s.submissions.single()
        assertEquals(ReviewMode.PARENT, sub.reviewMode)
        assertEquals(SubmissionStatus.PARENT_REVIEW, sub.status)
        assertEquals(0, bal(s))
        assertEquals(t0 + TimeKeys.DAY_MS, sub.autoPayDueAt)
    }

    @Test fun `4-4 AI는_거절하지_않고_보류만_A_0`() {
        var s = FamilyCommands.submitStudy(fresh(), "hw1", "영어", 30, false, t0)
        s = FamilyCommands.applyAiResult(s, "hw1", AiResult.HOLD, t0 + 3000)
        assertEquals(SubmissionStatus.PARENT_REVIEW, s.submissions[0].status)
        assertEquals(0, bal(s))
    }

    @Test fun `4-6 반려는_사유_필수_조건_없이_마이너스A_음수_허용`() {
        var s = aiPassed(40) // A = 20
        s = FamilyCommands.recordUsage(s, FamilyCommands.UsageBatch("u", yt, "유튜브", t0, t0, 60, 15))
        assertEquals(5, bal(s))
        expectDomainError { FamilyCommands.recordParentDecision(s, "hw1", Decision.REJECT, " ", t0) }
        s = FamilyCommands.recordParentDecision(s, "hw1", Decision.REJECT, "사진이 흐려요", t0)
        assertEquals(-15, bal(s)) // 5 − 20
        assertEquals(SubmissionStatus.REJECTED, s.submissions[0].status)
        // 음수 상태에서 사용 차감은 더 빼지 않는다
        s = FamilyCommands.recordUsage(s, FamilyCommands.UsageBatch("u2", yt, "유튜브", t0, t0, 60, 4))
        assertEquals(-15, bal(s))
        // 이후 지급으로 상계
        s = FamilyCommands.grant(s, 20, "청소 도움", "g1", t0)
        assertEquals(5, bal(s))
    }

    @Test fun `4-7 24시간_미결정이면_자동_지급_중복_없음`() {
        var s = aiPassed(30)
        val due = s.submissions[0].autoPayDueAt!!
        assertSame(s, FamilyCommands.autoPayOnTimeout(s, "hw1", due - 1))
        s = FamilyCommands.autoPayOnTimeout(s, "hw1", due)
        assertEquals(30, bal(s))
        assertEquals(SubmissionStatus.AUTO_APPROVED, s.submissions[0].status)
        assertSame(s, FamilyCommands.autoPayOnTimeout(s, "hw1", due + TimeKeys.DAY_MS))
    }

    @Test fun `4-7 D168 A가_0이면_T_전액_자동_지급`() {
        var s = FamilyCommands.submitStudy(fresh(Plan.NONE), "hw1", "과학", 25, true, t0)
        s = FamilyCommands.autoPayAllDue(s, t0 + TimeKeys.DAY_MS)
        assertEquals(25, bal(s))
    }

    @Test fun `4-8 D176 교체하면_이전_제출_교체됨_마이너스A_회수`() {
        var s = aiPassed(20) // A = 10
        assertEquals(10, bal(s))
        expectDomainError { FamilyCommands.replaceSubmission(fresh(), "x", "y", true, t0) }
        s = FamilyCommands.replaceSubmission(s, "hw1", "hw2", true, t0 + 10_000)
        assertEquals(0, bal(s))
        assertEquals(SubmissionStatus.SUPERSEDED, s.submissions.first { it.id == "hw1" }.status)
        val fresh = s.submissions.first { it.id == "hw2" }
        assertEquals(20, fresh.reward) // 같은 공부, 같은 T
        assertEquals("hw1", fresh.replaces)
        // 교체된 건에는 더 결정할 수 없다
        assertSame(s, FamilyCommands.recordParentDecision(s, "hw1", Decision.APPROVE, null, t0))
    }

    @Test fun `D158 체험은_주_3회_그다음은_부모_확인_다음_주_다시`() {
        var s = fresh(Plan.TRIAL)
        repeat(3) { i -> s = FamilyCommands.submitStudy(s, "hw$i", "수학", 10, true, t0 + i) }
        assertTrue(s.submissions.all { it.reviewMode == ReviewMode.AI })
        s = FamilyCommands.submitStudy(s, "hw4", "수학", 10, true, t0 + 10)
        assertEquals(ReviewMode.PARENT, s.submissions.last().reviewMode)
        s = FamilyCommands.submitStudy(s, "hw5", "수학", 10, true, t0 + 7 * TimeKeys.DAY_MS)
        assertEquals(ReviewMode.AI, s.submissions.last().reviewMode)
    }

    @Test fun `D158 유료는_무제한`() {
        var s = fresh(Plan.PAID)
        repeat(10) { i -> s = FamilyCommands.submitStudy(s, "p$i", "수학", 10, true, t0 + i) }
        assertTrue(s.submissions.all { it.reviewMode == ReviewMode.AI })
    }

    @Test fun `4-9 4-10 4-11 부모_지급은_사유_필수_같은_키_1회_양의_정수`() {
        var s = fresh()
        expectDomainError { FamilyCommands.grant(s, 10, "", "k", t0) }
        expectDomainError { FamilyCommands.grant(s, 0, "칭찬", "k", t0) }
        expectDomainError { FamilyCommands.grant(s, -5, "칭찬", "k", t0) }
        s = FamilyCommands.grant(s, 10, "설거지 도움", "k", t0)
        assertSame(s, FamilyCommands.grant(s, 10, "설거지 도움", "k", t0 + 1))
        assertEquals(10, bal(s))
        assertEquals("설거지 도움", s.transactions.single().reason)
    }

    // ───── 기능 6 · 보상 교환 ─────

    @Test fun `6-1 보상은_부모만_등록`() {
        val s = FamilyCommands.addReward(fresh(), Role.PARENT, "자전거", 100, "🚲", t0)
        assertEquals(RewardStatus.ACTIVE, s.rewards.last().status)
        expectDomainError { FamilyCommands.addReward(s, Role.CHILD, "레고", 500, "🧱", t0) }
    }

    @Test fun `6-2 6-3 잔액_부족이면_신청_불가_같은_키는_중복_차감_없음`() {
        var s = withBalance(fresh(), 100)
        val cheap = s.rewards.minBy { it.cost } // 150토큰
        expectDomainError { FamilyCommands.requestRedemption(s, cheap.id, "r1", t0) }
        s = FamilyCommands.demoAdjust(s, 100, t0)
        s = FamilyCommands.requestRedemption(s, cheap.id, "r1", t0)
        assertEquals(50, bal(s)) // 즉시 차감
        assertSame(s, FamilyCommands.requestRedemption(s, cheap.id, "r1", t0 + 1))
    }

    @Test fun `6-4 거부하면_환불_거래를_새로_기록_차감_거래는_그대로`() {
        var s = withBalance(fresh(), 200)
        val cheap = s.rewards.minBy { it.cost }
        s = FamilyCommands.requestRedemption(s, cheap.id, "r1", t0)
        val ex = s.exchanges.single()
        s = FamilyCommands.refuseRedemption(s, ex.id, t0)
        assertEquals(200, bal(s))
        assertTrue(s.transactions.any { it.idempotencyKey == ex.debitTxId && it.amount == -150 })
        assertEquals("rd-r1-refund", s.exchanges.single().refundTxId)
        assertSame(s, FamilyCommands.refuseRedemption(s, ex.id, t0)) // 두 번 환불 없음
    }

    @Test fun `6-5 제공함_다음_자녀_수령_확인으로_완료`() {
        var s = withBalance(fresh(), 200)
        val cheap = s.rewards.minBy { it.cost }
        s = FamilyCommands.requestRedemption(s, cheap.id, "r1", t0)
        val id = s.exchanges.single().id
        expectDomainError { FamilyCommands.confirmReceipt(s, id, t0) } // 아직 안 줌
        s = FamilyCommands.reportProvided(s, id, t0)
        assertEquals(ExchangeStatus.DELIVERED, s.exchanges.single().status)
        s = FamilyCommands.confirmReceipt(s, id, t0)
        assertEquals(ExchangeStatus.RECEIVED, s.exchanges.single().status)
        assertEquals(50, bal(s))
    }

    // ───── 발판 · 관리 기기 (UC-04) ─────

    @Test fun `UC04 부모가_시작해야_등록_권한_3개면_활성`() {
        var s = fresh()
        expectDomainError { FamilyCommands.reportPermission(s, "dev1", true, true, true, emptyList(), t0) }
        s = FamilyCommands.registerDevice(s, t0)
        assertEquals(DeviceStatus.PENDING, s.device!!.status)
        s = FamilyCommands.reportPermission(s, "dev1", true, false, true, listOf(DeviceApp(yt, "유튜브")), t0)
        assertEquals(DeviceStatus.PENDING, s.device!!.status) // 접근성 거부 → 대기
        assertEquals(1, s.deviceApps.size) // 앱 목록은 자녀 폰이 제공
        s = FamilyCommands.reportPermission(s, "dev1", true, true, true, emptyList(), t0 + 1)
        assertEquals(DeviceStatus.ACTIVE, s.device!!.status)
    }

    @Test fun `차단_명령은_osResult와_함께_기록_최근_20건`() {
        var s = fresh()
        repeat(25) { i -> s = FamilyCommands.recordDeviceCommand(s, DeviceCommand("c$i", "dev1", "BLOCK", OsResult.SUCCESS, t0 + i)) }
        assertEquals(20, s.deviceCommands.size)
        assertEquals(OsResult.SUCCESS, s.deviceCommands.last().osResult)
    }

    // ───── 보관 ─────

    @Test fun `보관해도_잔액은_그대로_거래는_보관함으로`() {
        var s = fresh()
        repeat(60) { i -> s = FamilyCommands.grant(s, 1, "칭찬", "old$i", t0 + i) }
        val later = t0 + 40 * TimeKeys.DAY_MS
        s = FamilyCommands.grant(s, 7, "칭찬", "new", later)
        val plan = FamilyCommands.compactionPlan(s, later)!!
        assertEquals(60, plan.archived.size)
        val c = FamilyCommands.applyCompaction(s, plan)
        assertEquals(bal(s), bal(c))
        assertEquals(TxType.CARRY_OVER, c.transactions.first().txType)
        assertEquals(2, c.transactions.size)
        assertSame(c, FamilyCommands.applyCompaction(c, plan)) // 두 번 적용 없음
    }

    @Test fun `FR-TOK-07 기본 문자 앱은 감시 제외 목록에 있다`() {
        listOf(
            "com.samsung.android.messaging", "com.google.android.apps.messaging",
            "com.android.mms", "com.android.messaging",
        ).forEach { assertTrue(it, it in Defaults.ALWAYS_EXCLUDED) }
    }
}
