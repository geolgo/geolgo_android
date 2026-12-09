package com.geolgo.app.domain

import kotlinx.serialization.Serializable

/*
 * 도메인 모델 — 논리 ERD v6.1(27개 엔티티) 중 핵심 6기능 + 최소 발판에 해당하는 엔티티.
 * 물리 저장은 "가족 문서 하나"(FamilyState)로 묶지만, 엔티티·칸·메서드 이름은 제출본 v26을 따른다.
 *   - 토큰 잔액 칸은 없다(3NF): 잔액 = 토큰 거래 금액의 합계 (LedgerMath.balance)
 *   - 약정 버전·보상은 불변: 바꾸면 새 버전 / 새 보상
 *   - 거래는 지우거나 고치지 않는다: 되돌릴 땐 반대 거래(회수·환불)를 새로 기록
 */

@Serializable
enum class Role { PARENT, CHILD }

/** 토큰 거래.txType (ERD v6.1) */
@Serializable
enum class TxType {
    DAILY_BASE,      // 하루 기본 지급 (D-164)
    USAGE_DEBIT,     // 앱 사용 차감 (1분 배치) — 잔액을 넘지 않는다
    STUDY_ADVANCE,   // AI 통과 선지급 +A (A = T ÷ 2, 올림)
    STUDY_FINAL,     // 부모 승인 잔여 지급 +(T − A)
    STUDY_AUTO,      // 24시간 미결정 자동 지급 +(T − A), A = 0이면 T 전액 (D-162 · D-168)
    STUDY_RECLAIM,   // 반려·교체 시 −A 회수 — 조건 없이, 음수 잔액 허용 (SM-07 · D-176)
    REWARD_DEBIT,    // 보상 교환 신청 즉시 차감 −가격
    REWARD_REFUND,   // 보상 거부 시 환불 +가격 (차감 거래는 그대로 둔다)
    PARENT_GRANT,    // 부모 추가 지급 (UC-06, 사유 필수)
    CARRY_OVER,      // 보관함으로 옮긴 오래된 거래의 합계 (원본은 보관함에 그대로)
    DEMO_ADJUST,     // 시연용 조정 (디버그 빌드에서만)
}

/** 토큰 거래 (TokenTransaction) { txType, amount, reason, idempotencyKey } */
@Serializable
data class TokenTransaction(
    val id: String,
    val txType: TxType,
    val amount: Int,
    val description: String,
    val createdAt: Long,
    val actor: Role? = null,
    val refId: String? = null,
    /** 사유 — 부모 지급(UC-06)과 반려에서는 필수 */
    val reason: String? = null,
    /** 멱등 키 — 같은 키 = 한 번만 기록 (TokenLedger.postOnce) */
    val idempotencyKey: String = id,
) {
    companion object {
        /** UsageRecord.findByPeriod 와 짝: 기간 안의 거래 */
        fun findByPeriod(all: List<TokenTransaction>, from: Long, to: Long) =
            all.filter { it.createdAt in from until to }
    }
}

/** 앱 목록.category (ERD v6.1 AppCatalog) */
@Serializable
enum class AppCategory(val label: String) {
    SHORT_FORM("SNS · 숏폼"),
    VIDEO("동영상"),
    GAME("게임"),
    MESSENGER("메신저"),
    COMIC("만화"),
    STUDY("학습"),
    OTHER("기타"),
}

/** 앱 배수 (AppRule) { packageName, multiplier, isExcluded }. 0배 = 무료(학습 앱) */
@Serializable
data class AppRule(
    val packageName: String,
    val label: String,
    val category: AppCategory,
    val multiplier: Double,
    val colorArgb: Long,
) {
    val isExcluded: Boolean get() = multiplier == 0.0
    fun getMultiplier(app: String?): Int = if (app == packageName) multiplier.toInt() else 0
}

/** 시간대 배수 (TimeSlotRule) { startTime, endTime, multiplier }. startHour > endHour 이면 자정을 넘는 구간 */
@Serializable
data class TimeSlotRule(
    val id: String,
    val label: String,
    val startHour: Int,
    val endHour: Int,
    val multiplier: Double,
) {
    fun contains(hour: Int): Boolean =
        if (startHour < endHour) hour in startHour until endHour
        else hour >= startHour || hour < endHour

    fun getMultiplier(atHour: Int): Int = if (contains(atHour)) multiplier.toInt() else 1

    val rangeText: String get() = "%02d:00 – %02d:00".format(startHour, endHour)
}

/** 서명 기록 (ApprovalRecord) { approverRole, signatureHash } */
@Serializable
data class Signature(
    val role: Role,
    val signedAt: Long,
    val signatureHash: String,
    val imagePngBase64: String? = null,
)

/** 약정 버전 (AgreementVersion) { version, dailyBaseTokens, studyRewardRate } — 불변. 바꾸면 version + 1 */
@Serializable
data class AgreementVersion(
    val version: Int,
    val dailyBaseTokens: Int,
    val studyRewardRate: Double,
    val appRules: List<AppRule>,
    val timeSlots: List<TimeSlotRule>,
    val createdAt: Long,
    val signatures: List<Signature> = emptyList(),
) {
    fun signedBy(role: Role): Signature? = signatures.firstOrNull { it.role == role }
    val fullySigned: Boolean get() = signedBy(Role.PARENT) != null && signedBy(Role.CHILD) != null
    fun ruleFor(pkg: String?): AppRule? = appRules.firstOrNull { it.packageName == pkg }
    fun slotAt(hour: Int): TimeSlotRule = timeSlots.firstOrNull { it.contains(hour) } ?: timeSlots.first()

    /** 1분당 차감 = 앱 배수 × 시간대 배수. 약속에 없는 앱은 0(관리 안 함) */
    fun getMultiplier(app: String?, atHour: Int): Int {
        val rule = ruleFor(app) ?: return 0
        return rule.getMultiplier(app) * slotAt(atHour).getMultiplier(atHour)
    }

    /** 양쪽 서명이 모인 제안을 새 버전으로 확정 */
    fun activate(records: List<Signature>, now: Long): AgreementVersion = copy(signatures = records, createdAt = now)

    /** 서명·버전·시각을 뺀 "규칙 내용"만 비교 */
    fun sameRulesAs(o: AgreementVersion): Boolean =
        dailyBaseTokens == o.dailyBaseTokens && studyRewardRate == o.studyRewardRate &&
            appRules == o.appRules && timeSlots == o.timeSlots
}

@Serializable
enum class RequestStatus { PENDING, APPROVED, REJECTED, CANCELLED }

/** 합의 요청 (ApprovalRequest) { requestId, requestType, version }. 이번 구현은 RULE_CHANGE 만 사용 */
@Serializable
data class ApprovalRequest(
    val id: String,
    val requestType: String = "RULE_CHANGE",
    val proposedBy: Role,
    val proposal: AgreementVersion,
    val records: List<Signature>,
    val status: RequestStatus = RequestStatus.PENDING,
    val createdAt: Long,
) {
    val version: Int get() = proposal.version
    fun signedBy(role: Role) = records.any { it.role == role }

    /** FR-AGR-06: 부모·자녀 둘 다 서명해야 적용 */
    fun isFullyApproved(): Boolean = signedBy(Role.PARENT) && signedBy(Role.CHILD)
}

/** 사용 기록 (UsageRecord) { minuteAt, packageName, chargeTokens } — 1분 배치. id = 배치 키(멱등) */
@Serializable
data class UsageRecord(
    val id: String,
    val packageName: String,
    val label: String,
    val startedAt: Long,
    val endedAt: Long,
    val seconds: Int,
    val tokens: Int,
    val dayKey: String,
    val txId: String? = null,
) {
    /** 그저께 이전 1분 기록을 (날짜, 앱)별로 묶은 합계 기록 (FamilyCommands.applyUsageRollup) */
    val isDailyRollup: Boolean get() = id.startsWith(FamilyCommands.DAILY_USAGE_PREFIX)
    val minuteAt: Long get() = startedAt
    val chargeTokens: Int get() = tokens

    companion object {
        fun findByPeriod(all: List<UsageRecord>, from: Long, to: Long) = all.filter { it.startedAt in from until to }
    }
}

/**
 * 인증 제출 상태 — SM-07
 *  AI_CHECKING     AI 판독 중
 *  ADVANCE_PAID    부모 확인 대기 (A > 0 선지급됨)
 *  PARENT_REVIEW   부모 확인 대기 (A = 0)
 *  APPROVED / AUTO_APPROVED / REJECTED / SUPERSEDED(교체됨)
 */
@Serializable
enum class SubmissionStatus { AI_CHECKING, ADVANCE_PAID, PARENT_REVIEW, APPROVED, AUTO_APPROVED, REJECTED, SUPERSEDED }

@Serializable
enum class ReviewMode { AI, PARENT }

/** AI 판독 결과. AI는 통과 또는 보류만 낸다 — 거절은 부모만 (FAIL·불확실·30초 초과 = HOLD) */
@Serializable
enum class AiResult { PASS, HOLD }

@Serializable
enum class Decision { APPROVE, REJECT }

/** 인증 제출 (HomeworkSubmission) { status, reviewMode, autoPayDueAt } — T(reward)는 «create» 시 고정 */
@Serializable
data class HomeworkSubmission(
    val id: String,
    val subject: String,
    val studyMinutes: Int,
    val reward: Int,
    val hasPhoto: Boolean,
    val reviewMode: ReviewMode,
    val status: SubmissionStatus,
    val submittedAt: Long,
    val aiResult: AiResult? = null,
    val advancePaid: Int = 0,
    val totalPaid: Int = 0,
    val autoPayDueAt: Long? = null,
    val decidedAt: Long? = null,
    val rejectReason: String? = null,
    val replaces: String? = null,
    val supersededBy: String? = null,
    val studyMode: String = "SELF",
) {
    /** 부모 확인 대기 (A > 0 이든 A = 0 이든) */
    val waitingForParent: Boolean
        get() = status == SubmissionStatus.ADVANCE_PAID || status == SubmissionStatus.PARENT_REVIEW

    /** [AI 통과] A = T ÷ 2 선지급, 24시간 자동 지급 예약 */
    fun markAdvancePaid(a: Int, now: Long) = copy(
        aiResult = AiResult.PASS, status = SubmissionStatus.ADVANCE_PAID,
        advancePaid = a, totalPaid = a, autoPayDueAt = now + TimeKeys.DAY_MS,
    )

    /** [LLM 자격 없음 / FAIL·불확실·30초 초과] A = 0 으로 부모 확인 대기, 24시간 자동 지급 예약 (D-168) */
    fun markParentReview(now: Long, ai: AiResult? = aiResult) = copy(
        aiResult = ai, status = SubmissionStatus.PARENT_REVIEW, advancePaid = 0, totalPaid = 0,
        autoPayDueAt = now + TimeKeys.DAY_MS,
    )

    fun approve(now: Long) = copy(status = SubmissionStatus.APPROVED, totalPaid = reward, decidedAt = now)
    fun reject(reason: String, now: Long) =
        copy(status = SubmissionStatus.REJECTED, totalPaid = 0, rejectReason = reason, decidedAt = now)
    fun autoPay(now: Long) = copy(status = SubmissionStatus.AUTO_APPROVED, totalPaid = reward, decidedAt = now)
    fun supersede(newId: String, now: Long) =
        copy(status = SubmissionStatus.SUPERSEDED, totalPaid = 0, supersededBy = newId, decidedAt = now)
}

@Serializable
enum class RewardStatus { ACTIVE, CHILD_IDEA, RETIRED }

/** 보상 (RewardItem) { name, price } — 가격을 바꾸면 새 보상. 부모만 등록 (D-163) */
@Serializable
data class RewardItem(
    val id: String,
    val name: String,
    val cost: Int,
    val emoji: String,
    val status: RewardStatus,
    val createdBy: Role,
    val createdAt: Long,
) {
    val price: Int get() = cost
}

/** 보상 교환 상태: 신청(차감됨) → 제공함 → 수령 확인(완료) / 거부(환불) */
@Serializable
enum class ExchangeStatus { REQUESTED, DELIVERED, RECEIVED, REFUSED }

/** 보상 교환 (RewardRedemption) { status, debitTxId, refundTxId } — 자녀 ID·보상 이름을 두지 않음(3NF) */
@Serializable
data class RewardRedemption(
    val id: String,
    val rewardId: String,
    val status: ExchangeStatus,
    val debitTxId: String,
    val requestedAt: Long,
    val refundTxId: String? = null,
    val closedAt: Long? = null,
    val requestKey: String = id,
    val providedAt: Long? = null,
) {
    /** 자녀 수령 확인 → 완료 (UC-09 5단계 · FR-SHOP-03②) */
    fun complete(now: Long) = copy(status = ExchangeStatus.RECEIVED, closedAt = now)
}

@Serializable
enum class Plan(val label: String) {
    TRIAL("무료 체험 · AI 확인 주 3회"),
    PAID("유료 구독 · AI 확인 무제한"),
    NONE("구독 없음 · 부모님 직접 확인"),
}

/** 구독 (Subscription) { trialUntil, weeklyLLMCount } — D-158 LLM 이용 자격 */
@Serializable
data class Subscription(
    val plan: Plan = Plan.TRIAL,
    val trialUntil: Long = 0,
    val llmWeekKey: String = "",
    val weeklyLLMCount: Int = 0,
) {
    fun usedThisWeek(now: Long): Int = if (llmWeekKey == TimeKeys.weekKey(now)) weeklyLLMCount else 0

    /** 남은 AI 확인 횟수. 무제한이면 Int.MAX_VALUE */
    fun llmLeft(now: Long): Int = when {
        plan == Plan.PAID -> Int.MAX_VALUE
        plan == Plan.TRIAL && now <= trialUntil -> (TRIAL_WEEKLY_LIMIT - usedThisWeek(now)).coerceAtLeast(0)
        else -> 0
    }

    /** [LLM 자격] = 체험 중 주 3회 이내 ∨ 유료 */
    fun canUseLLM(now: Long) = llmLeft(now) > 0

    companion object { const val TRIAL_WEEKLY_LIMIT = 3 }
}

/** 자녀 기기에 설치된 앱 (reportPermission 으로 자녀 폰이 제공) */
@Serializable
data class DeviceApp(val packageName: String, val label: String)

@Serializable
enum class DeviceStatus { PENDING, ACTIVE }

/** 관리 기기 (ManagedDevice) — 부모가 등록 시작(대기), 자녀 폰이 권한 허용을 보고하면 활성 (UC-04 · D-170) */
@Serializable
data class ManagedDevice(
    val deviceId: String,
    val status: DeviceStatus,
    val requestedAt: Long,
    val usageAccess: Boolean = false,
    val accessibility: Boolean = false,
    val overlay: Boolean = false,
    val activatedAt: Long? = null,
) {
    val allGranted: Boolean get() = usageAccess && accessibility && overlay
    fun activate(now: Long) = copy(status = DeviceStatus.ACTIVE, activatedAt = now)
}

/** 차단 적용 결과 — OS 수준 정지가 아니라 접근성 홈 복귀 + 오버레이의 결과 (기준서 §2-6) */
@Serializable
enum class OsResult { SUCCESS, PENDING, FAILED }

/** 차단 명령 (DeviceCommand) { commandType, osResult } */
@Serializable
data class DeviceCommand(
    val id: String,
    val deviceId: String,
    val commandType: String,
    val osResult: OsResult,
    val issuedAt: Long,
)

/** 시연용 설정 — 가족 전체가 같이 본다 */
@Serializable
data class DemoSettings(val hourOverride: Int? = null)

/** 가족 하나의 전체 상태 = 저장 단위(Firestore families/{familyId}) */
@Serializable
data class FamilyState(
    val familyId: String,
    val revision: Long = 0,
    val parentName: String,
    val childName: String,
    /** 잠금 화면 [보호자 전화] 번호 (FR-TOK-07 · 기준 5-5). 없으면 다이얼만 연다 */
    val parentPhone: String? = null,
    val inviteCode: String,
    val childLinked: Boolean,
    val createdAt: Long,
    val agreement: AgreementVersion,
    val agreementHistory: List<AgreementVersion> = emptyList(),
    val pendingRequest: ApprovalRequest? = null,
    val subscription: Subscription = Subscription(),
    val transactions: List<TokenTransaction> = emptyList(),
    val usage: List<UsageRecord> = emptyList(),
    val submissions: List<HomeworkSubmission> = emptyList(),
    val rewards: List<RewardItem> = emptyList(),
    val exchanges: List<RewardRedemption> = emptyList(),
    val deviceApps: List<DeviceApp> = emptyList(),
    val device: ManagedDevice? = null,
    val deviceCommands: List<DeviceCommand> = emptyList(),
    val demo: DemoSettings = DemoSettings(),
) {
    fun reward(id: String) = rewards.firstOrNull { it.id == id }
    fun nameOf(role: Role) = if (role == Role.PARENT) parentName else childName
}

/** 업무 규칙 위반 — 화면에 그대로 보여 줄 문장 */
class DomainException(message: String) : Exception(message)
