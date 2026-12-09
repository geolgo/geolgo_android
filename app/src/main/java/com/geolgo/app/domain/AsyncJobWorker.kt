package com.geolgo.app.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/*
 * 비동기 워커 (작업 큐) — 제출본 v26 UC-05 시퀀스의 AsyncJobWorker.
 *  - enqueue(job) / runNext(): AI 판독. 제출은 바로 "AI 판독 중"으로 응답하고, 판독은 여기서 따로 실행한다.
 *    큐에 들어온 뒤 30초 안에 결과가 없거나 실패하면 HOLD → A = 0 부모 확인 (NFR-PERF-03 · NFR-AVL-01, 수용 기준 4-4)
 *  - autoPayOnTimeout(id): 24시간 부모 미결정 자동 지급. 부모 메시지가 아니라 워커가 스스로 시작한다.
 *    시각은 저장소 시계(운영 = 서버 시각)라 기기 시간을 바꿔도 앞당겨지지 않는다 (FR-BYP-03).
 *  - 하루 기본 토큰, 오래된 거래 보관.
 * 모든 작업은 멱등이라 부모·자녀 기기에서 동시에 돌아도 한 번만 반영된다.
 */
class AsyncJobWorker(
    private val store: IFamilyStore,
    private val judge: IVisionJudge,
    private val scope: CoroutineScope,
    private val aiTimeoutMs: Long = AI_TIMEOUT_MS,
    /** [P01] 동시에 돌리는 AI 판독 수. 판독은 서로 다른 제출이라 정산은 저장소 트랜잭션이 직렬화한다 */
    private val parallelism: Int = AI_PARALLELISM,
    /** [P01] 큐 대기를 재는 시계 (단조 시계). 시험에서 바꿔 끼운다 */
    private val monoClock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    sealed interface WorkerJob {
        /** enqueuedAt: 큐에 들어온 시각(단조 시계 ms). 30초는 여기서부터 잰다 */
        data class AiReview(val submissionId: String, val subject: String, val enqueuedAt: Long = -1) : WorkerJob
    }

    private val queue = Channel<WorkerJob>(Channel.UNLIMITED)
    private val queued = ConcurrentHashMap.newKeySet<String>()
    private val listeners = ConcurrentHashMap<String, (AiResult) -> Unit>()
    /** [D01] 판독은 끝났지만 저장(커밋)에 실패한 결과 — 다시 시도할 때 AI를 또 부르지 않고 이 값으로 저장만 다시 한다 */
    private val uncommitted = ConcurrentHashMap<String, AiResult>()
    private var loops: List<Job> = emptyList()

    fun start() {
        if (loops.any { it.isActive }) return
        loops = List(parallelism.coerceAtLeast(1)) { scope.launch { while (isActive) { runNext() } } } +
            scope.launch {
                while (isActive) {
                    runCatching { tick() }
                    delay(30_000)
                }
            }
    }

    /** enqueue(job). 같은 제출은 한 번만 큐에 들어간다 */
    fun enqueue(job: WorkerJob, onDone: ((AiResult) -> Unit)? = null) {
        val j = job as WorkerJob.AiReview
        // 다시 넣을 때(tick) 처음 등록한 콜백을 빈 콜백으로 덮어쓰지 않는다
        if (onDone != null) listeners[j.submissionId] = onDone
        if (queued.add(j.submissionId)) queue.trySend(if (j.enqueuedAt < 0) j.copy(enqueuedAt = monoClock()) else j)
    }

    /** runNext(): 큐에서 하나 꺼내 처리 */
    suspend fun runNext() {
        val job = queue.receive()
        when (job) {
            is WorkerJob.AiReview -> try {
                val committed = review(job)
                // [D01] 저장이 확인된 결과만 알린다. 저장 실패면 알리지 않고, 다음 tick 에 다시 큐에 넣는다
                if (committed != null) listeners.remove(job.submissionId)?.invoke(committed)
            } finally {
                queued.remove(job.submissionId)
            }
        }
    }

    /**
     * AI 판독 → 결과 저장. 저장까지 끝난 결과를 돌려주고, 저장에 실패하면 null.
     *  - [D02] 이미 판독이 끝난(AI 판독 중이 아닌) 제출은 AI를 부르지 않는다
     *  - [P01] 30초는 큐에 들어온 시각부터 잰다. 기다리다 30초를 넘기면 AI를 부르지 않고 바로 HOLD(부모 확인)
     *  - [D01] 저장 실패를 삼키지 않는다
     */
    private suspend fun review(job: WorkerJob.AiReview): AiResult? {
        val cur = store.state.value?.submissions?.firstOrNull { it.id == job.submissionId }
        if (cur != null && cur.status != SubmissionStatus.AI_CHECKING) {
            uncommitted.remove(job.submissionId)
            return cur.aiResult // 이미 저장된 판독 결과(없으면 알리지 않음)
        }
        val result = uncommitted[job.submissionId] ?: run {
            val left = if (job.enqueuedAt < 0) aiTimeoutMs else aiTimeoutMs - (monoClock() - job.enqueuedAt)
            if (left <= 0) AiResult.HOLD
            else {
                val photo = runCatching { store.getPhoto(job.submissionId) }.getOrNull()
                withTimeoutOrNull(left) {
                    runCatching { judge.judge(photo, job.subject) }.getOrDefault(AiResult.HOLD)
                } ?: AiResult.HOLD
            }
        }
        return try {
            val saved = store.update { HomeworkReviewContext.onResult(it, job.submissionId, result, store.clock.now()) }
            uncommitted.remove(job.submissionId)
            val sub = saved.submissions.firstOrNull { it.id == job.submissionId }
            // 저장된 상태가 실제로 이 결과를 반영했는지 확인한 값을 알린다
            when (sub?.status) {
                SubmissionStatus.ADVANCE_PAID -> AiResult.PASS
                SubmissionStatus.PARENT_REVIEW -> AiResult.HOLD
                else -> result
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            uncommitted[job.submissionId] = result
            null
        }
    }

    /** autoPayOnTimeout(id): 24시간이 지난 부모 확인 대기 1건 자동 지급 */
    suspend fun autoPayOnTimeout(submissionId: String): FamilyState =
        store.update { FamilyCommands.autoPayOnTimeout(it, submissionId, store.clock.now()) }

    /**
     * 30초 주기 작업. [스트레스 S-03] 예전에는 할 일이 없어도 매번 트랜잭션(문서 전체 읽기)을 걸어
     * 하루 약 3,100회 읽었다 → 받아 둔 상태(state)로 먼저 확인하고, 바뀔 것이 있을 때만 트랜잭션을 건다.
     */
    suspend fun tick() {
        val s = store.state.value ?: return
        val now = store.clock.now()
        if (FamilyCommands.grantDailyBase(s, now) !== s) store.update { FamilyCommands.grantDailyBase(it, now) }
        s.submissions.filter { it.waitingForParent && (it.autoPayDueAt ?: Long.MAX_VALUE) <= now }
            .forEach { runCatching { autoPayOnTimeout(it.id) } }
        // 앱이 꺼져서 판독이 끊긴 제출, 저장에 실패한 판독 다시 실행
        s.submissions.filter {
            it.status == SubmissionStatus.AI_CHECKING && (now - it.submittedAt > aiTimeoutMs || uncommitted.containsKey(it.id))
        }.forEach { enqueue(WorkerJob.AiReview(it.id, it.subject)) }
        // 그저께 이전 1분 사용 기록 → 하루 합계 (원본 차감 거래는 보관함으로)
        FamilyCommands.usageRollupPlan(s, now)?.let { plan ->
            if (plan.debits.isNotEmpty()) store.archiveTransactions(plan.archiveKey, plan.debits)
            store.update { FamilyCommands.applyUsageRollup(it, plan) }
        }
        // 오래된 거래 보관 (보관함 쓰기 → 원장에서 합계로 대체)
        val s2 = store.state.value ?: return
        FamilyCommands.compactionPlan(s2, now)?.let { plan ->
            store.archiveTransactions(plan.carryKey, plan.archived)
            store.update { FamilyCommands.applyCompaction(it, plan) }
        }
    }

    companion object {
        const val AI_TIMEOUT_MS = 30_000L
        const val AI_PARALLELISM = 3
    }
}
