package com.geolgo.app.service

import com.geolgo.app.domain.AgreementVersion
import com.geolgo.app.domain.AsyncJobWorker
import com.geolgo.app.domain.Decision
import com.geolgo.app.domain.DeviceApp
import com.geolgo.app.domain.DeviceCommand
import com.geolgo.app.domain.DomainException
import com.geolgo.app.domain.FamilyCommands
import com.geolgo.app.domain.FamilyState
import com.geolgo.app.domain.IFamilyStore
import com.geolgo.app.domain.IPaymentVerifier
import com.geolgo.app.domain.IPushSender
import com.geolgo.app.domain.IUsageCollector
import com.geolgo.app.domain.LedgerMath
import com.geolgo.app.domain.OsResult
import com.geolgo.app.domain.Plan
import com.geolgo.app.domain.ReviewMode
import com.geolgo.app.domain.SubmissionStatus
import com.geolgo.app.domain.Role
import com.geolgo.app.domain.TimeKeys
import com.geolgo.app.domain.TokenLedger
import com.geolgo.app.domain.TokenTransaction
import com.geolgo.app.domain.UsageRecord
import com.geolgo.app.domain.AiResult
import com.geolgo.app.domain.HomeworkSubmission

/*
 * «control» 서비스 — 제출본 v26 클래스 ② · 시퀀스 10개의 이름 그대로.
 * 화면(ui)과 감시 서비스(device)는 이 계층만 부른다. 원장 변경은 전부 TokenLedger 를 거친다.
 *
 * 가족당 자녀 1명이라 시퀀스의 childId 매개변수는 생략한다 (가족 문서 = 자녀 1명).
 * 이 패키지는 android.* · firebase 를 import 하지 않는다 → JVM 단위 시험에서 그대로 돈다.
 */

// ───────────────────────── 기능 1 · 계획 합의 (UC-03) ─────────────────────────

class PolicyService(private val ledger: TokenLedger, private val push: IPushSender) {
    /** proposeRule(childId, rules) → 합의 요청 «create» + 상대에게 합의 요청 알림 */
    suspend fun proposeRule(by: Role, rules: AgreementVersion, signaturePng: String?): FamilyState {
        val s = ledger.execute { st, now -> FamilyCommands.proposeAgreement(st, by, rules, signaturePng, now) }
        push.send(other(by), "약속 변경 제안이 왔어요. 확인하고 서명해 주세요")
        return s
    }

    /** 첫 약속 정하기 (서명 전, 보호자가 직접 고침 — 제안 아님) */
    suspend fun setupAgreement(rules: AgreementVersion): FamilyState =
        ledger.execute { st, _ -> FamilyCommands.setupAgreement(st, rules) }

    /** 처음 약속(v1) 서명 */
    suspend fun signCurrent(role: Role, signaturePng: String?): FamilyState =
        ledger.execute { st, now -> FamilyCommands.signCurrentAgreement(st, role, signaturePng, now) }
}

class ApprovalService(private val ledger: TokenLedger, private val push: IPushSender) {
    /** approve(requestId, version, signature) → isFullyApproved() 이면 새 약정 버전 (불변) */
    suspend fun approve(requestId: String, version: Int, role: Role, signaturePng: String?): FamilyState {
        val s = ledger.execute { st, now -> FamilyCommands.signProposal(st, role, signaturePng, now, requestId, version) }
        if (s.pendingRequest == null && s.agreement.version == version) {
            push.send(Role.PARENT, "새 약속 v$version 이 적용됐어요")
            push.send(Role.CHILD, "새 약속 v$version 이 적용됐어요")
        }
        return s
    }

    /** close(거부) / 제안 철회 — 기존 약정 유지 */
    suspend fun close(): FamilyState = ledger.execute { st, _ -> FamilyCommands.withdrawProposal(st) }
}

private fun other(r: Role) = if (r == Role.PARENT) Role.CHILD else Role.PARENT

// ───────────────────────── 기능 2 · 사용량 인터페이스 (UC-08) ─────────────────────────

data class DayUsage(val date: String, val tokens: Int, val minutes: Int)
data class AppUsage(val packageName: String, val label: String, val seconds: Int, val tokens: Int)

/** 자녀용 보고서 — 앱별 기록 포함 */
data class ChildUsageReport(
    val balance: Int,
    val days: List<DayUsage>,
    val appsByDay: Map<String, List<AppUsage>>,
    val recent: List<TokenTransaction>,
)

/**
 * 부모용 요약 — **앱 이름 · 패키지 이름 필드가 아예 없다** (NFR-PRV-03 · FR-DASH-04, 수용 기준 2-3).
 * 화면에서 안 그리는 방식이 아니라 타입으로 막는다.
 */
data class ParentUsageSummary(
    val balance: Int,
    val days: List<DayUsage>,
    val todayTokens: Int,
    val todayMinutes: Int,
)

class UsageQueryService(private val ledger: TokenLedger) {
    private fun dayRange(date: java.time.LocalDate): Pair<Long, Long> {
        val zone = java.time.ZoneId.of("Asia/Seoul")
        return date.atStartOfDay(zone).toInstant().toEpochMilli() to date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }

    private fun days(s: FamilyState, now: Long, n: Int): List<Pair<String, List<UsageRecord>>> =
        TimeKeys.lastDays(now, n).map { d ->
            val (from, to) = dayRange(d)
            d.toString() to UsageRecord.findByPeriod(s.usage, from, to)
        }

    /** getUsageReport(childId, period) — 자녀 화면 */
    fun getUsageReport(s: FamilyState, now: Long, periodDays: Int = 7): ChildUsageReport {
        val d = days(s, now, periodDays)
        val (from, to) = dayRange(TimeKeys.date(now).minusDays((periodDays - 1).toLong())).first to now + 1
        return ChildUsageReport(
            balance = LedgerMath.balance(s),
            days = d.map { (k, recs) -> DayUsage(k, recs.sumOf { it.chargeTokens }, recs.sumOf { it.seconds } / 60) },
            appsByDay = d.associate { (k, recs) ->
                k to recs.groupBy { it.packageName }.map { (pkg, l) ->
                    AppUsage(pkg, l.first().label, l.sumOf { it.seconds }, l.sumOf { it.chargeTokens })
                }
            },
            recent = TokenTransaction.findByPeriod(s.transactions, from, to).sortedByDescending { it.createdAt },
        )
    }

    /** getUsageReport — 부모 화면: 잔액 · 전체 사용 시간만 (앱별 비공개) */
    fun getParentSummary(s: FamilyState, now: Long, periodDays: Int = 7): ParentUsageSummary {
        val d = days(s, now, periodDays).map { (k, recs) -> DayUsage(k, recs.sumOf { it.chargeTokens }, recs.sumOf { it.seconds } / 60) }
        return ParentUsageSummary(LedgerMath.balance(s), d, d.last().tokens, d.last().minutes)
    }
}

// ───────────────────────── 기능 3 · 4ⓐ · 공부 인증 (UC-05) ─────────────────────────

class HomeworkService(private val ledger: TokenLedger, private val worker: AsyncJobWorker?, private val push: IPushSender) {
    /** submitHomework(id, images): T 고정 «create» → requestReview → (AI면) 워커 큐 */
    suspend fun submitHomework(id: String, subject: String, minutes: Int, hasPhoto: Boolean, onAiDone: (AiResult) -> Unit = {}): HomeworkSubmission {
        var created = false
        val s = ledger.execute { st, now -> FamilyCommands.submitStudy(st, id, subject, minutes, hasPhoto, now).also { created = it !== st } }
        val sub = s.submissions.first { it.id == id }
        afterSubmit(sub, created, onAiDone)
        return sub
    }

    /** 교체: 부모 확인 대기 중 새 사진 → 이전 제출 교체됨 + −A 회수 (D-176) */
    suspend fun replaceHomework(oldId: String, newId: String, hasPhoto: Boolean, onAiDone: (AiResult) -> Unit = {}): HomeworkSubmission {
        var created = false
        val s = ledger.execute { st, now -> FamilyCommands.replaceSubmission(st, oldId, newId, hasPhoto, now).also { created = it !== st } }
        val sub = s.submissions.first { it.id == newId }
        afterSubmit(sub, created, onAiDone)
        return sub
    }

    /**
     * [D02] 같은 제출을 다시 보내면(이미 승인·반려된 건 포함) 도메인은 기존 상태를 그대로 돌려준다.
     * 예전에는 reviewMode == AI 만 보고 다시 큐에 넣어 AI를 또 불렀다 → "AI 판독 중"일 때만 큐에 넣고,
     * 부모 알림은 이번에 새로 만들어진 제출에만 보낸다.
     */
    private fun afterSubmit(sub: HomeworkSubmission, created: Boolean, onAiDone: (AiResult) -> Unit) {
        when {
            sub.status == SubmissionStatus.AI_CHECKING -> worker?.enqueue(AsyncJobWorker.WorkerJob.AiReview(sub.id, sub.subject), onAiDone)
            created && sub.waitingForParent -> push.send(Role.PARENT, "공부 인증이 왔어요. 확인해 주세요")
        }
    }

    /** recordParentDecision(id, decision) — 반려는 사유 필수 */
    suspend fun recordParentDecision(id: String, decision: Decision, reason: String? = null): FamilyState {
        var changed = false
        val s = ledger.execute { st, now -> FamilyCommands.recordParentDecision(st, id, decision, reason, now).also { changed = it !== st } }
        // [D03] 실제로 상태가 바뀐(커밋된) 결정만 알린다. 이미 승인된 건에 반려를 눌러도(무시됨) 반려 알림이 가지 않는다
        if (changed) push.send(Role.CHILD, if (decision == Decision.APPROVE) "공부 인증이 승인됐어요" else "공부 인증이 반려됐어요")
        return s
    }
}

// ───────────────────────── 기능 4ⓑ · 부모 직접 지급 (UC-06) ─────────────────────────

class TokenGrantService(private val ledger: TokenLedger, private val push: IPushSender) {
    /** grant(childId, amount, reason, key) — 사유 없으면 지급 불가, 같은 키면 기존 결과 */
    suspend fun grant(amount: Int, reason: String, key: String): FamilyState {
        val before = ledger.isKeyUsed("grant-$key")
        val s = ledger.execute { st, now -> FamilyCommands.grant(st, amount, reason, key, now) }
        if (!before) push.send(Role.CHILD, "추가 토큰 ${amount}개를 받았어요")
        return s
    }
}

// ───────────────────────── 기능 5 · 사용시간 관리 (UC-07) ─────────────────────────

/** receiveBatch 결과 — 감시 서비스가 경고/차단을 정한다 */
data class BatchResult(val balance: Int, val warn: Boolean, val block: Boolean)

class UsageService(private val ledger: TokenLedger) {
    /** receiveBatch(events): getMultiplier(app, time) 로 계산된 1분 묶음을 postOnce(−차감, key) */
    suspend fun receiveBatch(batches: List<FamilyCommands.UsageBatch>): BatchResult {
        var s: FamilyState? = null
        for (b in batches) s = ledger.execute { st, _ -> FamilyCommands.recordUsage(st, b) }
        val bal = s?.let(LedgerMath::balance) ?: ledger.balance()
        return BatchResult(bal, LedgerMath.isLow(bal), LedgerMath.isBlocked(bal))
    }
}

class DeviceControlService(private val ledger: TokenLedger, private val collector: IUsageCollector) {
    /**
     * requestBlock(childId) → sendBlockCommand(deviceId).
     * 시퀀스의 "OS 앱 차단"은 논리적 표현 — 실제로는 접근성 홈 복귀 + 오버레이 차단 화면이고,
     * 적용 결과를 DeviceCommand.osResult 에 기록한다 (기준서 §2-6).
     */
    suspend fun requestBlock(deviceId: String, packageName: String): OsResult {
        val result = runCatching { collector.sendBlockCommand(deviceId, packageName) }.getOrDefault(OsResult.FAILED)
        runCatching {
            ledger.execute { st, now ->
                FamilyCommands.recordDeviceCommand(st, DeviceCommand("cmd-$deviceId-${now / 60_000}-$packageName",
                    deviceId, "BLOCK", result, now))
            }
        }
        return result
    }
}

// ───────────────────────── 기능 6 · 보상 교환 (UC-09) ─────────────────────────

class RewardService(private val ledger: TokenLedger, private val push: IPushSender) {
    suspend fun register(name: String, cost: Int, emoji: String): FamilyState =
        ledger.execute { st, now -> FamilyCommands.addReward(st, Role.PARENT, name, cost, emoji, now) }

    suspend fun retire(rewardId: String): FamilyState = ledger.execute { st, _ -> FamilyCommands.retireReward(st, rewardId) }

    /** requestRedemption(childId, rewardId, key): isKeyUsed(key) → 기존 결과 반환 (중복 차감 없음) */
    suspend fun requestRedemption(rewardId: String, key: String): FamilyState {
        if (ledger.isKeyUsed("rd-$key-debit")) return ledger.state.value ?: throw DomainException("가족 정보가 없어요")
        val s = ledger.execute { st, now -> FamilyCommands.requestRedemption(st, rewardId, key, now) }
        push.send(Role.PARENT, "보상 교환 신청이 왔어요")
        return s
    }

    /** reportProvided(id) — 부모 [제공함] */
    suspend fun reportProvided(id: String): FamilyState = ledger.execute { st, now -> FamilyCommands.reportProvided(st, id, now) }

    /** confirmReceipt(id) — 자녀 수령 확인 → complete() */
    suspend fun confirmReceipt(id: String): FamilyState = ledger.execute { st, now -> FamilyCommands.confirmReceipt(st, id, now) }

    /** 부모 [거부] — postOnce(+가격 환불, key) */
    suspend fun refuse(id: String): FamilyState {
        var changed = false
        val s = ledger.execute { st, now -> FamilyCommands.refuseRedemption(st, id, now).also { changed = it !== st } }
        if (changed) push.send(Role.CHILD, "보상을 줄 수 없어서 토큰을 돌려줬어요") // D03과 같은 유형: 이미 처리된 건은 알리지 않음
        return s
    }
}

// ───────────────────────── 발판 · 관리 기기 (UC-04) · 구독 (UC-10) ─────────────────────────

class DeviceManagementService(private val ledger: TokenLedger, private val push: IPushSender) {
    /** 설치 앱 목록만 제공 (등록 전에도) — 보호자가 약속에 넣을 앱을 고를 수 있게 */
    suspend fun reportApps(apps: List<DeviceApp>): FamilyState =
        ledger.execute { st, _ -> FamilyCommands.reportApps(st, apps) }

    /** registerDevice(childId, deviceId) — 부모만 시작 (D-170) */
    suspend fun registerDevice(): FamilyState {
        val s = ledger.execute { st, now -> FamilyCommands.registerDevice(st, now) }
        push.send(Role.CHILD, "보호자가 이 폰을 관리 기기로 등록하려고 해요. 권한을 허용해 주세요")
        return s
    }

    /** reportPermission(deviceId, 결과) — 자녀 폰이 권한 3종 결과와 설치 앱 목록을 제공 */
    suspend fun reportPermission(deviceId: String, usage: Boolean, accessibility: Boolean, overlay: Boolean, apps: List<DeviceApp>): FamilyState =
        ledger.execute { st, now -> FamilyCommands.reportPermission(st, deviceId, usage, accessibility, overlay, apps, now) }

    suspend fun unregister(): FamilyState = ledger.execute { st, _ -> FamilyCommands.unregisterDevice(st) }
}

class SubscriptionService(private val ledger: TokenLedger, private val payment: IPaymentVerifier) {
    /** purchase(parentId, purchaseToken) — 결제는 가짜 어댑터. 실패하면 이전 상태 유지 */
    suspend fun purchase(plan: Plan): FamilyState? {
        if (!payment.verify(plan)) return null
        return ledger.execute { st, now -> FamilyCommands.setPlan(st, plan, now) }
    }
}

/** UC-02 — issueInvite / redeemInvite (6자리 코드 즉시 연결, D-169) */
class FamilyLinkService(private val store: IFamilyStore, private val ledger: TokenLedger) {
    suspend fun issueInvite(parentName: String, childName: String, childLinked: Boolean): FamilyState =
        store.createFamily(parentName, childName, childLinked)

    suspend fun findInvite(code: String): String? = store.findFamilyByInvite(code.trim())

    suspend fun redeemInvite(childName: String): FamilyState =
        ledger.execute { st, _ -> FamilyCommands.linkChild(st, childName) }

    /** 잠금 화면 [보호자 전화] 번호 등록 */
    suspend fun setParentPhone(phone: String): FamilyState =
        ledger.execute { st, _ -> FamilyCommands.setParentPhone(st, phone) }
}
