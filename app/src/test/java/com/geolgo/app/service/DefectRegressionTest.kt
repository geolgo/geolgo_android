package com.geolgo.app.service

import com.geolgo.app.domain.AiResult
import com.geolgo.app.domain.AsyncJobWorker
import com.geolgo.app.domain.Decision
import com.geolgo.app.domain.Defaults
import com.geolgo.app.domain.FamilyCommands
import com.geolgo.app.domain.FamilyState
import com.geolgo.app.domain.IClock
import com.geolgo.app.domain.IFamilyStore
import com.geolgo.app.domain.IPushSender
import com.geolgo.app.domain.IVisionJudge
import com.geolgo.app.domain.LedgerMath
import com.geolgo.app.domain.Plan
import com.geolgo.app.domain.Role
import com.geolgo.app.domain.SubmissionStatus
import com.geolgo.app.domain.TimeKeys
import com.geolgo.app.domain.TokenLedger
import com.geolgo.app.domain.TokenTransaction
import com.geolgo.app.domain.TxType
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 테스트 결함 회귀 시험 — 2026-12-08 수정분.
 *  - UC-05 본시험(v0.8) 결함 D01 · D02 · D03 · E04 · P01
 *  - 성능·스트레스·보안 시험(지명) S-01 문서 1MiB · S-03 워커 읽기
 * 각 시험은 수정 전 코드에서 실패하고, 수정 후 통과한다.
 */
class DefectRegressionTest {
    private var clockNow = 1_795_000_000_000L

    /** 메모리 저장소 — 저장 실패 주입, 트랜잭션 횟수 측정 */
    private inner class MemStore(init: FamilyState? = null) : IFamilyStore {
        private val m = Mutex()
        private val _s = MutableStateFlow(init ?: signed(FamilyCommands.setPlan(
            Defaults.newFamily("f", "엄마", "하윤", "123456", true, clockNow), Plan.TRIAL, clockNow)))
        val archive = mutableMapOf<String, List<TokenTransaction>>()
        var failNextUpdates = 0
        val updates = AtomicInteger()
        override val state: StateFlow<FamilyState?> = _s
        override val backendName = "mem"
        override val clock = IClock { clockNow }
        override fun attach(familyId: String?) {}
        override suspend fun update(command: (FamilyState) -> FamilyState): FamilyState = m.withLock {
            updates.incrementAndGet()
            if (failNextUpdates > 0) { failNextUpdates--; throw IllegalStateException("주입한 저장 실패") }
            val cur = _s.value!!
            val next = command(cur)
            if (next === cur) cur else next.copy(revision = cur.revision + 1).also { _s.value = it }
        }
        override suspend fun archiveTransactions(key: String, txs: List<TokenTransaction>) { archive[key] = txs }
        override suspend fun createFamily(parentName: String, childName: String, childLinked: Boolean) = _s.value!!
        override suspend fun findFamilyByInvite(code: String): String? = null
        override suspend fun putPhoto(submissionId: String, jpeg: ByteArray) {}
        override suspend fun getPhoto(submissionId: String): ByteArray? = byteArrayOf(1)
    }

    private fun signed(s: FamilyState) =
        FamilyCommands.signCurrentAgreement(FamilyCommands.signCurrentAgreement(s, Role.PARENT, null, clockNow), Role.CHILD, null, clockNow)

    private class CountingJudge(val result: AiResult = AiResult.PASS, val delayMs: Long = 0) : IVisionJudge {
        val calls = AtomicInteger()
        override suspend fun judge(image: ByteArray?, subject: String): AiResult {
            calls.incrementAndGet(); if (delayMs > 0) delay(delayMs); return result
        }
    }

    private val sent = mutableListOf<Pair<Role, String>>()
    private val push = IPushSender { to, msg -> sent += to to msg }

    // ───── D01 · 저장 실패에도 PASS 콜백 ─────

    @Test fun `D01 저장에_실패하면_PASS를_알리지_않고_다시_시도해_저장된_뒤에만_알린다`() = runBlocking {
        val store = MemStore(); val judge = CountingJudge(AiResult.PASS)
        val worker = AsyncJobWorker(store, judge, this)
        val hw = HomeworkService(TokenLedger(store), worker, push)
        val done = mutableListOf<AiResult>()
        hw.submitHomework("hw1", "수학", 40, true) { done += it }

        store.failNextUpdates = 1
        worker.runNext()
        assertTrue("저장 실패인데 콜백이 불렸다: $done", done.isEmpty())
        assertEquals(SubmissionStatus.AI_CHECKING, store.state.value!!.submissions.single().status)
        assertTrue(store.state.value!!.transactions.none { it.txType == TxType.STUDY_ADVANCE })

        worker.tick() // 저장 못 한 판독을 다시 큐에 넣는다
        worker.runNext()
        assertEquals(listOf(AiResult.PASS), done)
        assertEquals(SubmissionStatus.ADVANCE_PAID, store.state.value!!.submissions.single().status)
        assertEquals("다시 저장할 때 AI를 또 부르지 않는다", 1, judge.calls.get())
    }

    // ───── D02 · 완료된 인증에 AI 재호출 ─────

    @Test fun `D02 승인까지_끝난_제출을_다시_보내도_AI를_부르지_않고_부모_알림도_없다`() = runBlocking {
        val store = MemStore(); val judge = CountingJudge(AiResult.PASS)
        val worker = AsyncJobWorker(store, judge, this)
        val hw = HomeworkService(TokenLedger(store), worker, push)
        hw.submitHomework("hw1", "수학", 40, true)
        worker.runNext()
        hw.recordParentDecision("hw1", Decision.APPROVE)
        assertEquals(1, judge.calls.get())
        val before = sent.size

        val again = hw.submitHomework("hw1", "수학", 40, true) // 같은 제출 재전송
        assertEquals(SubmissionStatus.APPROVED, again.status)
        assertNull("큐에 다시 들어가면 안 된다", kotlinx.coroutines.withTimeoutOrNull(200) { worker.runNext() })
        assertEquals(1, judge.calls.get())
        assertEquals(before, sent.size)
    }

    @Test fun `D02 부모_직접_확인_제출을_다시_보내도_부모_알림은_한_번`() = runBlocking {
        val store = MemStore() // NONE 요금제 → 부모 직접 확인
        val hw = HomeworkService(TokenLedger(store), null, push)
        TokenLedger(store).execute { s, now -> FamilyCommands.setPlan(s, Plan.NONE, now) }
        hw.submitHomework("hw1", "수학", 40, true)
        hw.submitHomework("hw1", "수학", 40, true)
        assertEquals(1, sent.count { it.first == Role.PARENT })
    }

    // ───── D03 · 무효 반려에 반려 알림 ─────

    @Test fun `D03 이미_승인된_건에_반려를_눌러도_반려_알림이_가지_않는다`() = runBlocking {
        val store = MemStore()
        val hw = HomeworkService(TokenLedger(store), AsyncJobWorker(store, CountingJudge(), this), push)
        hw.submitHomework("hw1", "수학", 40, true)
        TokenLedger(store).execute { s, now -> FamilyCommands.applyAiResult(s, "hw1", AiResult.HOLD, now) }
        hw.recordParentDecision("hw1", Decision.APPROVE)
        sent.clear()
        hw.recordParentDecision("hw1", Decision.REJECT, "사진이 흐려요") // 무시되는 결정
        assertEquals(SubmissionStatus.APPROVED, store.state.value!!.submissions.single().status)
        assertTrue("무시된 반려에 알림: $sent", sent.isEmpty())
    }

    @Test fun `D03 같은_유형 이미_거부한_교환을_다시_거부해도_알림은_한_번`() = runBlocking {
        val store = MemStore(); val ledger = TokenLedger(store)
        ledger.execute { s, now -> FamilyCommands.demoSetBalance(s, 500, now) }
        val rewards = RewardService(ledger, push)
        rewards.register("아이스크림", 100, "🍦")
        val rewardId = store.state.value!!.rewards.first().id
        rewards.requestRedemption(rewardId, "k1")
        val exId = store.state.value!!.exchanges.single().id
        sent.clear()
        rewards.refuse(exId); rewards.refuse(exId)
        assertEquals(1, sent.size)
    }

    // ───── E04 · 극단 보상값 오버플로 ─────

    @Test fun `E04 선지급_계산은_Int_최댓값에서도_음수가_되지_않는다`() {
        assertEquals(1_073_741_824, LedgerMath.advanceOf(Int.MAX_VALUE))
        assertEquals(16, LedgerMath.advanceOf(31))
        assertEquals(15, LedgerMath.advanceOf(30))
        assertEquals(1, LedgerMath.advanceOf(1))
        assertEquals(0, LedgerMath.advanceOf(0))
        for (t in listOf(1, 2, 3, 41, 999, Int.MAX_VALUE - 1, Int.MAX_VALUE)) {
            val a = LedgerMath.advanceOf(t)
            assertTrue("T=$t A=$a", a >= 0 && a <= t && t - a <= a)
        }
    }

    // ───── WB-5 발견 · 보호자 전화번호 ─────

    @Test fun `WB5 보호자_전화번호는_숫자만_저장하고_잘못된_값은_거부한다`() {
        val s = MemStore().state.value!!
        assertEquals("01012345678", FamilyCommands.setParentPhone(s, "010-1234-5678").parentPhone)
        assertEquals("+821012345678", FamilyCommands.setParentPhone(s, "+82 10-1234-5678").parentPhone)
        assertNull(FamilyCommands.setParentPhone(FamilyCommands.setParentPhone(s, "01012345678"), "  ").parentPhone)
        for (bad in listOf("1234", "0101234567890123", "010+1234")) {
            assertTrue(bad, runCatching { FamilyCommands.setParentPhone(s, bad) }.exceptionOrNull() is com.geolgo.app.domain.DomainException)
        }
        val saved = FamilyCommands.setParentPhone(s, "010-1234-5678")
        assertTrue("같은 번호면 저장 생략", FamilyCommands.setParentPhone(saved, "01012345678") === saved)
    }

    @Test fun `WB5 기본_문자_앱과_연락처는_항상_감시_대상에서_빠진다`() {
        for (p in listOf("com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms"))
            assertTrue(p, p in Defaults.ALWAYS_EXCLUDED)
    }

    @Test fun `E04b 공부_시간은_24시간까지만_받아_T가_왜곡되지_않는다`() {
        val s = MemStore().state.value!!
        val ok = FamilyCommands.submitStudy(s, "hw1", "수학", 1_440, true, clockNow)
        assertEquals(1_440, ok.submissions.single().studyMinutes)
        for (bad in listOf(1_441, Int.MAX_VALUE))
            assertTrue(runCatching { FamilyCommands.submitStudy(s, "hw2", "수학", bad, true, clockNow) }.exceptionOrNull() is com.geolgo.app.domain.DomainException)
    }

    // ───── P01 · 30초 기준이 큐 대기를 빼고 쟀음 ─────

    @Test fun `P01 큐에_들어온_시각부터_제한시간을_재서_모든_판독이_제한시간_안에_끝난다`() = runBlocking {
        val timeout = 1_000L; val aiDelay = 150L; val n = 20
        val store = MemStore()
        TokenLedger(store).execute { s, now -> FamilyCommands.setPlan(s, Plan.PAID, now) }
        val judge = CountingJudge(AiResult.PASS, aiDelay)
        val worker = AsyncJobWorker(store, judge, this, aiTimeoutMs = timeout, parallelism = 1)
        val hw = HomeworkService(TokenLedger(store), worker, push)
        val started = System.nanoTime()
        val finishedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
        repeat(n) { i -> hw.submitHomework("hw$i", "수학", 30, true) { finishedAt["hw$i"] = (System.nanoTime() - started) / 1_000_000 } }
        val loop = launch { while (true) worker.runNext() }
        while (finishedAt.size < n) delay(20)
        loop.cancel()
        val worst = finishedAt.values.max()
        assertTrue("가장 늦은 판독 ${worst}ms > 제한 ${timeout}ms + 여유", worst <= timeout + aiDelay + 200)
        val subs = store.state.value!!.submissions
        assertEquals(n, subs.count { it.status == SubmissionStatus.ADVANCE_PAID || it.status == SubmissionStatus.PARENT_REVIEW })
        assertTrue("제한을 넘긴 건은 AI를 부르지 않는다 (calls=${judge.calls.get()})", judge.calls.get() < n)
    }

    @Test fun `P01 판독을_여러_개_동시에_돌려도_정산은_정확하다`() = runBlocking {
        val store = MemStore()
        TokenLedger(store).execute { s, now -> FamilyCommands.setPlan(s, Plan.PAID, now) }
        val judge = CountingJudge(AiResult.PASS, 30)
        val worker = AsyncJobWorker(store, judge, this, aiTimeoutMs = 5_000, parallelism = 3)
        val hw = HomeworkService(TokenLedger(store), worker, push)
        val done = AtomicInteger()
        repeat(12) { i -> hw.submitHomework("hw$i", "수학", 31, true) { done.incrementAndGet() } }
        val loops = List(3) { launch { while (true) worker.runNext() } }
        while (done.get() < 12) delay(10)
        loops.forEach { it.cancel() }
        val s = store.state.value!!
        assertEquals(12, s.submissions.count { it.status == SubmissionStatus.ADVANCE_PAID })
        assertEquals(12 * 16, s.transactions.filter { it.txType == TxType.STUDY_ADVANCE }.sumOf { it.amount })
        assertEquals(12, judge.calls.get())
    }

    // ───── S-03 · 워커가 30초마다 문서 전체를 읽음 ─────

    @Test fun `S03 할_일이_없으면_tick이_트랜잭션을_걸지_않는다`() = runBlocking {
        val store = MemStore()
        val worker = AsyncJobWorker(store, CountingJudge(), this)
        worker.tick() // 오늘 기본 토큰 지급 — 1회
        val after = store.updates.get()
        repeat(2_880) { clockNow += 30_000; worker.tick() } // 하루(24시간) = 30초 × 2,880번
        // 하루 동안 트랜잭션은 날이 바뀔 때 기본 토큰 1회뿐 (예전: tick 마다 1회 → 2,880회)
        assertEquals(after + 1, store.updates.get())
    }

    // ───── S-01 · 가족 문서 1MiB ─────

    private fun usageDays(store: MemStore, days: Int, minutesPerDay: Int) = runBlocking {
        val ledger = TokenLedger(store); val usage = UsageService(ledger)
        val worker = AsyncJobWorker(store, CountingJudge(), this)
        repeat(days) {
            worker.tick()
            ledger.execute { s, now -> FamilyCommands.grant(s, minutesPerDay, "시험", "g-$now", now) }
            val dayStart = clockNow
            usage.receiveBatch((0 until minutesPerDay).map { m ->
                FamilyCommands.UsageBatch("b-dev-${dayStart / 60_000 + m}-yt", "com.google.android.youtube", "유튜브",
                    dayStart + m * 60_000L, dayStart + (m + 1) * 60_000L, 60, 1)
            })
            clockNow += TimeKeys.DAY_MS
        }
        worker.tick()
    }

    @Test fun `S01 그저께_이전_사용은_하루_합계로_묶여_기록_수가_늘지_않고_잔액과_보고서는_그대로다`() {
        val store = MemStore()
        usageDays(store, 10, 60)
        val s = store.state.value!!
        // 원본 1분 기록은 최근 7일(최대 7일 × 60건)만, 나머지는 날짜·앱마다 1건
        assertTrue("사용 기록 ${s.usage.size}건", s.usage.size <= 7 * 60 + 10)
        assertTrue("차감 거래 ${s.transactions.count { it.txType == TxType.USAGE_DEBIT }}건",
            s.transactions.count { it.txType == TxType.USAGE_DEBIT } <= 7 * 60 + 10)
        // 잔액 = 보관한 원본까지 합친 원장과 같다 (차감 600 = 지급 600 → 기본 토큰만 남음)
        val debited = s.transactions.filter { it.txType == TxType.USAGE_DEBIT }.sumOf { it.amount }
        assertEquals(-600, debited)
        assertEquals(store.archive.values.flatten().sumOf { it.amount },
            s.transactions.filter { it.id.startsWith(FamilyCommands.DAILY_DEBIT_PREFIX) }.sumOf { it.amount })
        // 자녀 보고서: 7일 모두 하루 60분 · 60토큰 그대로
        val report = UsageQueryService(TokenLedger(store)).getUsageReport(s, clockNow - TimeKeys.DAY_MS, 7)
        assertTrue(report.days.all { it.minutes == 60 && it.tokens == 60 })
        assertTrue(report.appsByDay.values.all { l -> l.single().seconds == 3_600 })
    }

    @Test fun `S01 7일_안에_늦게_온_오프라인_배치는_지연_정산되고_재전송은_중복_차감하지_않는다`() {
        val store = MemStore()
        usageDays(store, 5, 30)
        val s = store.state.value!!
        val bal = LedgerMath.balance(s)
        val day = clockNow - 4 * TimeKeys.DAY_MS + 3 * 3_600_000L // 4일 전, 아직 원본으로 두는 날
        val late = FamilyCommands.UsageBatch("b-dev-late4", "com.google.android.youtube", "유튜브", day, day + 60_000, 60, 1)
        val once = FamilyCommands.recordUsage(s, late)
        assertEquals(bal - 1, LedgerMath.balance(once)) // 배치에 담긴 토큰 1개 그대로 정산
        assertTrue(FamilyCommands.recordUsage(once, late) === once)
    }

    @Test fun `S01 이미_합계로_묶은_날의_늦은_배치는_중복_차감하지_않는다`() {
        val store = MemStore()
        usageDays(store, 12, 30)
        val s = store.state.value!!
        val oldDay = clockNow - 10 * TimeKeys.DAY_MS
        val late = FamilyCommands.UsageBatch("b-dev-late", "com.google.android.youtube", "유튜브", oldDay, oldDay + 60_000, 60, 1)
        val resend = FamilyCommands.recordUsage(s, late)
        assertTrue(resend === s)
    }

    @Test fun `S01 묶기는_하루에_한_번만_일어난다`() = runBlocking {
        val store = MemStore()
        usageDays(store, 10, 20)
        val n = store.updates.get()
        val worker = AsyncJobWorker(store, CountingJudge(), this)
        repeat(100) { worker.tick() } // 같은 시각에 반복 → 추가 트랜잭션 없음
        assertEquals(n, store.updates.get())
        assertFalse(store.archive.isEmpty())
    }
}
