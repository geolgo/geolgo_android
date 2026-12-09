package com.geolgo.app.domain

import com.geolgo.app.service.UsageMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [테스트 드라이버] 주요기능 ② 토큰 소진 시 잠금 — 화이트박스 단위 테스트 (담당: 유창호)
 *
 * 잠금 판단(UsageMonitorService 5단계)에 들어가는 값을 만드는 도메인 메서드를 직접 호출한다.
 *   잠금 = 약속된 앱 사용 중 ∧ 분당 비용 > 0 ∧ LedgerMath.isBlocked(잔액) ∧ 직전 잠금 후 2초 초과
 *          (H: 제외 앱→null · K: 양쪽 서명 전이면 null) (A·B·C)  (L: 판정 · D·E·F: 잔액 값 · M: 정산 전 잠정 잔액)
 *   잔액 = 서버 잔액 − UsageMeter.pendingTokens()  (아직 정산 안 된 사용분을 반올림해 미리 뺀다)
 * 대상 버전: geolgo/geolgo_android 브랜치 feat/core-6-features main 브랜치 커밋 7a98da8 (2026-12-03 PR #1 머지)
 *
 * 케이스 번호(WB-5-□□)는 「걸고_화이트박스_테스트케이스_토큰소진잠금_WB-5.md」와 1:1 대응.
 * 커버리지 기준: 분기(결정) 커버리지 + 조건 커버리지 + 경계값 (Ch12 p.53)
 * 실행: Android Studio → 이 파일 ▶ 또는 ./gradlew test  (Android 없이 JVM에서 돈다)
 */
class TokenLockWhiteBoxTest {

    private val t0 = 1_795_000_000_000L // 고정 시각
    private val youtube = "com.google.android.youtube"  // ×2
    private val instagram = "com.instagram.android"     // ×3
    private val duolingo = "com.duolingo"               // ×0

    private val day = TimeSlotRule("day", "낮", 6, 15, 1.0)        // startHour < endHour
    private val night = TimeSlotRule("night", "밤", 22, 6, 2.0)    // 자정을 넘는 구간

    // ───────── 드라이버 보조 (테스트 데이터 준비) ─────────

    private fun fresh(): FamilyState = Defaults.newFamily("fam_wb", "엄마", "하윤", "123456", true, t0)
    private fun withBalance(n: Int): FamilyState = FamilyCommands.demoSetBalance(fresh(), n, t0)
    private fun bal(s: FamilyState): Int = LedgerMath.balance(s)
    private fun batch(id: String, tokens: Int, pkg: String = youtube) =
        FamilyCommands.UsageBatch(id, pkg, "유튜브", t0, t0 + 60_000, 60, tokens)

    // ═════════ A. TimeSlotRule.contains(hour) — 결정 startHour < endHour ═════════

    @Test fun A1_낮_시작경계_6시는_포함() = assertTrue(day.contains(6))
    @Test fun A2_낮_14시는_포함() = assertTrue(day.contains(14))
    @Test fun A3_낮_끝경계_15시는_미포함() = assertFalse(day.contains(15))
    @Test fun A4_밤_22시는_포함_조건1참() = assertTrue(night.contains(22))
    @Test fun A5_밤_5시는_포함_조건1거짓_조건2참() = assertTrue(night.contains(5))
    @Test fun A6_밤_6시는_미포함_조건1거짓_조건2거짓() = assertFalse(night.contains(6))

    // ═════════ B. AgreementVersion.slotAt(hour) — 결정: 맞는 구간 있음 / 없음 ═════════

    @Test fun B1_기본약속_10시는_낮() = assertEquals("day", fresh().agreement.slotAt(10).id)
    @Test fun B2_기본약속_23시는_밤() = assertEquals("night", fresh().agreement.slotAt(23).id)

    @Test fun B3_구간이_비면_첫_구간으로_대체() {
        val onlyDay = fresh().agreement.copy(timeSlots = listOf(day))
        assertEquals("day", onlyDay.slotAt(20).id) // 20시는 어느 구간에도 없음 → first()
    }

    // ═════════ C. LedgerMath.costPerMinute(a, pkg, hour) — 결정: 약속에 있는 앱인가 ═════════

    @Test fun C1_지금앱이_null이면_0() = assertEquals(0.0, LedgerMath.costPerMinute(fresh().agreement, null, 10), 0.0)
    @Test fun C2_약속에_없는_앱은_0() =
        assertEquals(0.0, LedgerMath.costPerMinute(fresh().agreement, "com.android.chrome", 10), 0.0)
    @Test fun C3_유튜브_낮은_2() = assertEquals(2.0, LedgerMath.costPerMinute(fresh().agreement, youtube, 10), 0.0)
    @Test fun C4_유튜브_밤은_4() = assertEquals(4.0, LedgerMath.costPerMinute(fresh().agreement, youtube, 23), 0.0)
    @Test fun C5_듀오링고_0배는_0() = assertEquals(0.0, LedgerMath.costPerMinute(fresh().agreement, duolingo, 23), 0.0)
    @Test fun C6_인스타_낮은_3() = assertEquals(3.0, LedgerMath.costPerMinute(fresh().agreement, instagram, 10), 0.0)

    // ═════════ D. LedgerMath.balance(s) — 반복: 0회 / n회 ═════════

    @Test fun D1_거래가_없으면_잔액_0() = assertEquals(0, bal(fresh()))

    @Test fun D2_거래_합계가_잔액() {
        var s = FamilyCommands.grantDailyBase(fresh(), t0)        // +60
        s = FamilyCommands.recordUsage(s, batch("ub_d2", 15))     // −15
        assertEquals(45, bal(s))
    }

    // ═════════ E. FamilyCommands.recordUsage(s, b) — 결정 ①중복 배치 ②차감액 > 0 ═════════

    @Test fun E1_같은_배치ID는_무시() {
        val s = FamilyCommands.recordUsage(withBalance(10), batch("ub_e1", 3))
        assertSame(s, FamilyCommands.recordUsage(s, batch("ub_e1", 3)))
        assertEquals(7, bal(s))
    }

    @Test fun E2_잔액보다_적게_쓰면_그만큼_차감() {
        val s = FamilyCommands.recordUsage(withBalance(10), batch("ub_e2", 3))
        assertEquals(7, bal(s))
        assertEquals(-3, s.transactions.last().amount)
    }

    @Test fun E3_잔액과_같게_쓰면_정확히_0() {
        val s = FamilyCommands.recordUsage(withBalance(6), batch("ub_e3", 6))
        assertEquals(0, bal(s))
    }

    @Test fun E4_잔액보다_많이_쓰면_잔액까지만_차감() {
        val s = FamilyCommands.recordUsage(withBalance(2), batch("ub_e4", 5))
        assertEquals(0, bal(s))                 // 음수 잔액 없음
        assertEquals(2, s.usage.last().tokens)  // 기록도 실제 차감액
    }

    @Test fun E5_잔액0이면_차감거래_없이_사용기록만() {
        val before = withBalance(0)
        val s = FamilyCommands.recordUsage(before, batch("ub_e5", 2))
        assertEquals(before.transactions.size, s.transactions.size)
        assertEquals(0, s.usage.last().tokens)
        assertNull(s.usage.last().txId)
    }

    @Test fun E6_잔액이_음수여도_더_내려가지_않음() {
        val minus = FamilyCommands.demoAdjust(fresh(), -5, t0)
        val s = FamilyCommands.recordUsage(minus, batch("ub_e6", 2))
        assertEquals(-5, bal(s))
    }

    @Test fun E7_요청이_0이면_차감_없음() {
        val s = FamilyCommands.recordUsage(withBalance(10), batch("ub_e7", 0))
        assertEquals(10, bal(s))
        assertNull(s.usage.last().txId)
    }

    @Test fun E8_요청이_음수여도_토큰이_늘지_않음() {
        val s = FamilyCommands.recordUsage(withBalance(10), batch("ub_e8", -3))
        assertEquals(10, bal(s))
    }

    // ═════════ F. 잔액 회복(잠금 해제 입력) — demoAdjust / demoSetBalance ═════════

    @Test fun F1_잔액0에서_10_추가하면_10() =
        assertEquals(10, bal(FamilyCommands.demoAdjust(withBalance(0), 10, t0)))

    @Test fun F2_변화량_0이면_상태_그대로() {
        val s = withBalance(5)
        assertSame(s, FamilyCommands.demoAdjust(s, 0, t0))
    }

    @Test fun F3_음수_목표는_0으로() = assertEquals(0, bal(FamilyCommands.demoSetBalance(withBalance(5), -3, t0)))

    // ═════════ L. LedgerMath.isBlocked / isLow — 차단·경고 판정 (5-1b, 경계값) ═════════

    @Test fun L1_잔액0은_차단() = assertTrue(LedgerMath.isBlocked(0))
    @Test fun L2_잔액_음수도_차단() = assertTrue(LedgerMath.isBlocked(-1))
    @Test fun L3_잔액1은_차단_아님() = assertFalse(LedgerMath.isBlocked(1))
    @Test fun L4_잔액0은_경고_아님_차단범위() = assertFalse(LedgerMath.isLow(0))
    @Test fun L5_잔액1은_경고() = assertTrue(LedgerMath.isLow(1))
    @Test fun L6_잔액3은_경고_상한경계() = assertTrue(LedgerMath.isLow(LedgerMath.LOW_BALANCE))
    @Test fun L7_잔액4는_경고_아님() = assertFalse(LedgerMath.isLow(4))

    // ═════════ M. UsageMeter — 정산 전 잠정 잔액 (잠금 판단에 쓰는 balance 의 뺄셈 항) ═════════
    //   tokensOf(cost) = floor(cost + 0.5) 를 0 아래로 내리지 않음 → 반올림 경계 0.5

    @Test fun M1_소수_0점49는_0토큰() = assertEquals(0, UsageMeter.tokensOf(0.49))
    @Test fun M2_소수_0점5는_1토큰_반올림경계() = assertEquals(1, UsageMeter.tokensOf(0.5))
    @Test fun M3_소수_1점49는_1토큰() = assertEquals(1, UsageMeter.tokensOf(1.49))
    @Test fun M4_음수_이월은_0토큰() = assertEquals(0, UsageMeter.tokensOf(-0.4))

    @Test fun M5_분당0인_앱은_쌓이지_않음() {
        val m = UsageMeter()
        repeat(60) { m.tick(duolingo, "듀오링고", 0.0, t0 + it * 1000L) }
        assertEquals(0, m.pendingTokens())
    }

    @Test fun M6_잔액1_유튜브_낮_14초면_아직_안잠김() {
        val m = UsageMeter()
        repeat(14) { m.tick(youtube, "유튜브", 2.0, t0 + it * 1000L) }   // 14 × 2/60 = 0.47
        assertFalse(LedgerMath.isBlocked(1 - m.pendingTokens()))
    }

    @Test fun M7_잔액1_유튜브_낮_16초면_정산_전에도_잠김() {
        val m = UsageMeter()
        repeat(16) { m.tick(youtube, "유튜브", 2.0, t0 + it * 1000L) }   // 16 × 2/60 = 0.53 → 1
        assertTrue(LedgerMath.isBlocked(1 - m.pendingTokens()))
    }

    // ═════════ H. Defaults.ALWAYS_EXCLUDED — 잠그면 안 되는 앱 (FR-TOK-07) ═════════

    @Test fun H1_전화앱은_감시_제외() {
        assertTrue("com.android.dialer" in Defaults.ALWAYS_EXCLUDED)
        assertTrue("com.samsung.android.dialer" in Defaults.ALWAYS_EXCLUDED)
        assertTrue("com.google.android.dialer" in Defaults.ALWAYS_EXCLUDED)
    }

    @Test fun H2_설정앱은_감시_제외() = assertTrue("com.android.settings" in Defaults.ALWAYS_EXCLUDED)

    @Test fun H3_유료앱은_제외목록에_없음() = assertFalse(youtube in Defaults.ALWAYS_EXCLUDED)

    // ═════════ K. AgreementVersion.fullySigned — 약속이 활성화돼야 감시·차단 (managed 조건) ═════════

    @Test fun K1_아무도_서명_안했으면_비활성() = assertFalse(fresh().agreement.fullySigned)

    @Test fun K2_보호자만_서명하면_비활성() {
        val s = FamilyCommands.signCurrentAgreement(fresh(), Role.PARENT, null, t0)
        assertFalse(s.agreement.fullySigned)
    }

    @Test fun K3_양쪽_서명하면_활성() {
        var s = FamilyCommands.signCurrentAgreement(fresh(), Role.PARENT, null, t0)
        s = FamilyCommands.signCurrentAgreement(s, Role.CHILD, null, t0)
        assertTrue(s.agreement.fullySigned)
    }

    @Test fun K4_서명_전_약속을_고치면_서명이_지워져_비활성() {
        val signed = FamilyCommands.signCurrentAgreement(fresh(), Role.PARENT, null, t0)
        val draft = signed.agreement.copy(appRules = signed.agreement.appRules.map {
            if (it.packageName == youtube) it.copy(multiplier = 3.0) else it
        })
        val s = FamilyCommands.setupAgreement(signed, draft)
        assertTrue(s.agreement.signatures.isEmpty())
        assertFalse(s.agreement.fullySigned)
    }

    // ═════════ S. 경로 시나리오 — 잠금 조건의 입력값이 실제로 만들어지는가 ═════════

    @Test fun S1_잔액6_유튜브_낮_3분이면_잠금조건_성립() {
        var s = withBalance(6)
        val cost = LedgerMath.costPerMinute(s.agreement, youtube, 10)
        repeat(3) { i -> s = FamilyCommands.recordUsage(s, batch("ub_s1_$i", cost.toInt())) }
        assertTrue(cost > 0)
        assertEquals(0, bal(s))
        assertTrue(LedgerMath.isBlocked(bal(s)))   // → 잠금 조건(비용 > 0 ∧ 차단) 참
    }

    @Test fun S2_잔액0이어도_0배_앱은_잠금조건_불성립() {
        val s = withBalance(0)
        assertEquals(0.0, LedgerMath.costPerMinute(s.agreement, duolingo, 10), 0.0) // 비용 > 0 거짓
    }

    @Test fun S3_잔액0에서_회복하면_잠금조건_불성립() {
        val s = FamilyCommands.demoAdjust(withBalance(0), 10, t0)
        assertFalse(LedgerMath.isBlocked(bal(s)))  // 차단 거짓 → 잠금 해제
    }
}
