package com.geolgo.app.domain

import kotlinx.serialization.Serializable

/*
 * 업무 규칙(도메인). 모든 함수는 "지금 상태 → 다음 상태"를 돌려주는 순수 함수다.
 *  - 저장 구현(기기 안 저장 / Firestore)이 이 함수를 하나의 트랜잭션 안에서 실행한다
 *    → 읽기 → 규칙 적용 → 쓰기가 한 트랜잭션 (원장 불변식 2)
 *  - 바뀐 것이 없으면 같은 객체를 그대로 돌려준다(저장 생략).
 *  - 모든 거래는 멱등 키를 가진다. 같은 키 = 한 번만 기록 (postOnce, 원장 불변식 3)
 *  - 규칙 위반은 DomainException.
 *
 * 호출은 service 계층(«control»)에서만 한다. 화면이 이 객체를 직접 부르지 않는다.
 */
object FamilyCommands {

    private const val KEEP_DAYS = 30
    private const val KEEP_HISTORY = 5
    private const val KEEP_COMMANDS = 20

    // ───────────────────────── 원장 (TokenLedger 브리지의 규칙 쪽) ─────────────────────────

    fun isKeyUsed(s: FamilyState, key: String): Boolean = s.transactions.any { it.idempotencyKey == key }

    /** 같은 키가 이미 있으면 생략(기존 결과 유지), 없으면 거래 1건 추가 */
    fun postOnce(s: FamilyState, tx: TokenTransaction): FamilyState =
        if (isKeyUsed(s, tx.idempotencyKey)) s else s.copy(transactions = s.transactions + tx)

    private fun tx(
        type: TxType, amount: Int, desc: String, now: Long, actor: Role?, key: String,
        ref: String? = null, reason: String? = null,
    ) = TokenTransaction(key, type, amount, desc, now, actor, ref, reason, key)

    // ───────────────────────── 하루 기본 토큰 (D-164) ─────────────────────────

    /** 오늘 기본 토큰이 아직 없으면 지급. 키 = 날짜 → 두 기기가 동시에 해도 한 번만 */
    fun grantDailyBase(s: FamilyState, now: Long): FamilyState {
        val base = s.agreement.dailyBaseTokens
        if (base <= 0) return s
        val key = "daily-" + TimeKeys.dayKey(now)
        return postOnce(s, tx(TxType.DAILY_BASE, base, "오늘의 기본 토큰 (약속 v${s.agreement.version})", now, null, key))
    }

    // ───────────────────────── 기능 5 · 앱 사용 차감 (UC-07, D-159) ─────────────────────────

    /** 1분 배치. id = 멱등 키 `b-{deviceId}-{분 epoch}-{앱}` */
    @Serializable
    data class UsageBatch(
        val id: String,
        val packageName: String,
        val label: String,
        val startedAt: Long,
        val endedAt: Long,
        val seconds: Int,
        val tokensRequested: Int,
    )

    /**
     * UsageService.receiveBatch 의 규칙. 같은 배치가 다시 오면 무시(멱등, 수용 기준 5-7).
     * 차감은 잔액을 넘지 않는다 → 일반 사용 차감으로 음수 잔액 0건 (5-8).
     * 잔액이 이미 음수(회수 때문)면 더 빼지 않는다.
     */
    fun recordUsage(s: FamilyState, b: UsageBatch): FamilyState {
        if (s.usage.any { it.id == b.id }) return s
        // [스트레스 S-01] 이미 하루 합계로 묶은 날의 배치는 원래 ID가 없어 중복인지 가릴 수 없다 → 기록·차감하지 않는다.
        // 묶는 날은 7일 이전뿐이라, 오프라인으로 일주일 넘게 밀린 배치만 해당된다.
        val day = TimeKeys.dayKey(b.startedAt)
        if (s.usage.any { it.isDailyRollup && it.dayKey == day }) return s
        val tokens = b.tokensRequested.coerceIn(0, LedgerMath.balance(s).coerceAtLeast(0))
        val key = "use-" + b.id
        val rec = UsageRecord(b.id, b.packageName, b.label, b.startedAt, b.endedAt, b.seconds, tokens,
            TimeKeys.dayKey(b.startedAt), if (tokens > 0) key else null)
        val next = s.copy(usage = s.usage + rec)
        if (tokens <= 0) return next
        return postOnce(next, tx(TxType.USAGE_DEBIT, -tokens, "앱 사용 차감 · ${b.label} ${(b.seconds + 30) / 60}분",
            b.endedAt, Role.CHILD, key, ref = b.id))
    }

    // ───────────────────────── 기능 4ⓑ · 부모 직접 지급 (UC-06) ─────────────────────────

    /** grant(childId, amount, reason, key): 사유 필수(4-9), 같은 키면 기존 결과(4-10), 양의 정수(4-11) */
    fun grant(s: FamilyState, amount: Int, reason: String, key: String, now: Long): FamilyState {
        val k = "grant-$key"
        if (isKeyUsed(s, k)) return s
        val r = reason.trim()
        if (r.isEmpty()) throw DomainException("지급 사유를 적어 주세요")
        if (amount !in 1..1000) throw DomainException("1~1000토큰 사이의 정수로 줄 수 있어요")
        return postOnce(s, tx(TxType.PARENT_GRANT, amount, "${s.parentName}의 추가 토큰 · $r", now, Role.PARENT, k, reason = r))
    }

    // ───────────────────────── 기능 3 · 공부 인증 (UC-05 전반) ─────────────────────────

    /** submitHomework: T = 공부 분 × 환산율로 «create» 시 고정(3-1). 같은 id 두 번 = 1건(3-4) */
    fun submitStudy(s: FamilyState, id: String, subject: String, minutes: Int, hasPhoto: Boolean, now: Long): FamilyState {
        if (s.submissions.any { it.id == id }) return s
        if (minutes < 1) throw DomainException("1분 이상 공부해야 인증할 수 있어요")
        // [재시험 VX-E04b] 입력 상한이 없어 분 × 환산율이 Int 범위를 넘으면 T가 왜곡됐다 → 한 번 인증은 하루(24시간)까지
        if (minutes > MAX_STUDY_MINUTES) throw DomainException("한 번에 인증할 수 있는 공부 시간은 24시간까지예요")
        val reward = LedgerMath.studyReward(minutes, s.agreement.studyRewardRate)
        val sub = HomeworkSubmission(
            id = id, subject = subject, studyMinutes = minutes, reward = reward, hasPhoto = hasPhoto,
            reviewMode = ReviewMode.PARENT, status = SubmissionStatus.PARENT_REVIEW, submittedAt = now,
        )
        return HomeworkReviewContext.requestReview(s, sub, now)
    }

    // ───────────────────────── 기능 4ⓐ · AI · 부모 확인 (UC-05 후반, SM-07) ─────────────────────────

    /** HomeworkReviewContext.onResult: PASS → +A 선지급 / HOLD(FAIL·불확실·30초 초과) → A = 0 부모 확인 */
    fun applyAiResult(s: FamilyState, subId: String, result: AiResult, now: Long): FamilyState {
        val sub = s.submissions.firstOrNull { it.id == subId } ?: return s
        if (sub.status != SubmissionStatus.AI_CHECKING) return s
        return when (result) {
            AiResult.PASS -> {
                val a = LedgerMath.advanceOf(sub.reward)
                val next = s.replace(sub.markAdvancePaid(a, now))
                if (a > 0) postOnce(next, tx(TxType.STUDY_ADVANCE, a,
                    "AI 확인 통과 · ${sub.subject} ${sub.studyMinutes}분 (먼저 ${a}토큰)", now, null, "hw-${sub.id}-adv", sub.id))
                else next
            }
            AiResult.HOLD -> s.replace(sub.markParentReview(now, AiResult.HOLD))
        }
    }

    /** recordParentDecision(id, decision): 승인 +(T − A) / 반려 [사유 있음] −A 회수 (조건 없이, 음수 허용) */
    fun recordParentDecision(s: FamilyState, subId: String, decision: Decision, reason: String?, now: Long): FamilyState {
        val sub = s.submissions.firstOrNull { it.id == subId } ?: throw DomainException("인증을 찾을 수 없어요")
        if (!sub.waitingForParent) {
            if (sub.status == SubmissionStatus.AI_CHECKING) throw DomainException("AI가 아직 확인 중이에요")
            return s // 이미 처리됨 — 기존 결과 유지
        }
        return when (decision) {
            Decision.APPROVE -> {
                val rest = sub.reward - sub.advancePaid
                val next = s.replace(sub.approve(now))
                if (rest > 0) postOnce(next, tx(TxType.STUDY_FINAL, rest,
                    "공부 인증 승인 · ${sub.subject} ${sub.studyMinutes}분", now, Role.PARENT, "hw-${sub.id}-final", sub.id))
                else next
            }
            Decision.REJECT -> {
                val r = reason?.trim().orEmpty()
                if (r.isEmpty()) throw DomainException("거절 사유를 적어 주세요")
                val next = s.replace(sub.reject(r, now))
                reclaim(next, sub, "공부 인증 거절 · 먼저 준 토큰 회수", Role.PARENT, now, r)
            }
        }
    }

    /** SM-07 −A 회수. 잔액이 A보다 적어도 그대로 −A (음수 허용 — 기준서 §2-4) */
    private fun reclaim(s: FamilyState, sub: HomeworkSubmission, desc: String, actor: Role?, now: Long, reason: String?): FamilyState =
        if (sub.advancePaid <= 0) s
        else postOnce(s, tx(TxType.STUDY_RECLAIM, -sub.advancePaid, desc, now, actor, "hw-${sub.id}-reclaim", sub.id, reason))

    /** AsyncJobWorker.autoPayOnTimeout(id): 24시간 [부모 미결정] → +(T − A), A = 0이면 T 전액 (D-162 · D-168) */
    fun autoPayOnTimeout(s: FamilyState, subId: String, now: Long): FamilyState {
        val sub = s.submissions.firstOrNull { it.id == subId } ?: return s
        val due = sub.autoPayDueAt ?: return s
        if (!sub.waitingForParent || due > now) return s
        val rest = sub.reward - sub.advancePaid
        val next = s.replace(sub.autoPay(now))
        return if (rest > 0) postOnce(next, tx(TxType.STUDY_AUTO, rest,
            "24시간 지나 자동 지급 · ${sub.subject} ${sub.studyMinutes}분", now, null, "hw-${sub.id}-auto", sub.id))
        else next
    }

    fun autoPayAllDue(s: FamilyState, now: Long): FamilyState =
        s.submissions.filter { it.waitingForParent && (it.autoPayDueAt ?: Long.MAX_VALUE) <= now }
            .fold(s) { acc, sub -> autoPayOnTimeout(acc, sub.id, now) }

    /**
     * 교체 (D-176 · BR-R07): 부모 확인 대기 중 새 사진 제출 → 이전 제출은 교체됨 + −A 회수(음수 허용),
     * 새 제출은 같은 공부(같은 T)로 다시 검토를 받는다.
     */
    fun replaceSubmission(s: FamilyState, oldId: String, newId: String, hasPhoto: Boolean, now: Long): FamilyState {
        if (s.submissions.any { it.id == newId }) return s
        val old = s.submissions.firstOrNull { it.id == oldId } ?: throw DomainException("인증을 찾을 수 없어요")
        if (!old.waitingForParent) throw DomainException("부모님이 확인하기 전에만 사진을 바꿀 수 있어요")
        var next = s.replace(old.supersede(newId, now))
        next = reclaim(next, old, "사진 교체 · 먼저 받은 토큰 회수", Role.CHILD, now, null)
        val fresh = HomeworkSubmission(
            id = newId, subject = old.subject, studyMinutes = old.studyMinutes, reward = old.reward, hasPhoto = hasPhoto,
            reviewMode = ReviewMode.PARENT, status = SubmissionStatus.PARENT_REVIEW, submittedAt = now, replaces = old.id,
        )
        return HomeworkReviewContext.requestReview(next, fresh, now)
    }

    internal fun FamilyState.replace(sub: HomeworkSubmission) =
        copy(submissions = submissions.map { if (it.id == sub.id) sub else it })

    // ───────────────────────── 기능 6 · 보상 교환 (UC-09, D-163) ─────────────────────────

    /** 부모만 등록한다 (6-1). 등록 즉시 마켓에 오른다 */
    fun addReward(s: FamilyState, by: Role, name: String, cost: Int, emoji: String, now: Long): FamilyState {
        if (by != Role.PARENT) throw DomainException("보상은 부모님이 등록해요")
        val n = name.trim()
        if (n.isEmpty()) throw DomainException("보상 이름을 적어 주세요")
        if (cost !in 1..100_000) throw DomainException("필요한 토큰 수를 확인해 주세요")
        return s.copy(rewards = s.rewards + RewardItem(newId("rw_"), n, cost, emoji, RewardStatus.ACTIVE, by, now))
    }

    /** 마켓에서 내리기 — 교환 기록이 가리킬 수 있으니 지우지 않고 RETIRED */
    fun retireReward(s: FamilyState, rewardId: String): FamilyState =
        s.copy(rewards = s.rewards.map { if (it.id == rewardId) it.copy(status = RewardStatus.RETIRED) else it })

    /** requestRedemption(childId, rewardId, key): isKeyUsed → 기존 결과 / 잔액 부족 → 신청 불가 / −가격 즉시 차감 */
    fun requestRedemption(s: FamilyState, rewardId: String, key: String, now: Long): FamilyState {
        if (s.exchanges.any { it.requestKey == key }) return s
        val debitKey = "rd-$key-debit"
        if (isKeyUsed(s, debitKey)) return s
        val rw = s.reward(rewardId) ?: throw DomainException("보상을 찾을 수 없어요")
        if (rw.status != RewardStatus.ACTIVE) throw DomainException("지금은 교환할 수 없는 보상이에요")
        val bal = LedgerMath.balance(s)
        if (bal < rw.cost) throw DomainException("토큰이 ${rw.cost - bal}개 더 필요해요")
        val exId = "rd-$key"
        val next = postOnce(s, tx(TxType.REWARD_DEBIT, -rw.cost, "보상 교환 신청 · ${rw.name}", now, Role.CHILD, debitKey, exId))
        return next.copy(exchanges = next.exchanges + RewardRedemption(exId, rw.id, ExchangeStatus.REQUESTED, debitKey, now, requestKey = key))
    }

    /** reportProvided(id): 부모가 [제공함] */
    fun reportProvided(s: FamilyState, exId: String, now: Long): FamilyState {
        val ex = s.exchanges.firstOrNull { it.id == exId } ?: throw DomainException("교환 신청을 찾을 수 없어요")
        if (ex.status != ExchangeStatus.REQUESTED) return s
        return s.copyExchange(ex.copy(status = ExchangeStatus.DELIVERED, providedAt = now))
    }

    /** confirmReceipt(id): 자녀 수령 확인 → complete() (6-5) */
    fun confirmReceipt(s: FamilyState, exId: String, now: Long): FamilyState {
        val ex = s.exchanges.firstOrNull { it.id == exId } ?: throw DomainException("교환 신청을 찾을 수 없어요")
        if (ex.status == ExchangeStatus.RECEIVED) return s
        if (ex.status != ExchangeStatus.DELIVERED) throw DomainException("부모님이 아직 보상을 주지 않았어요")
        return s.copyExchange(ex.complete(now))
    }

    /** 부모 [거부]: +가격 환불 거래를 새로 기록. 차감 거래는 지우지 않는다 (6-4) */
    fun refuseRedemption(s: FamilyState, exId: String, now: Long): FamilyState {
        val ex = s.exchanges.firstOrNull { it.id == exId } ?: throw DomainException("교환 신청을 찾을 수 없어요")
        if (ex.status != ExchangeStatus.REQUESTED) return s
        val rw = s.reward(ex.rewardId)
        val paid = -(s.transactions.firstOrNull { it.idempotencyKey == ex.debitTxId }?.amount ?: -(rw?.cost ?: 0))
        val refundKey = "rd-${ex.requestKey}-refund"
        val next = postOnce(s, tx(TxType.REWARD_REFUND, paid, "보상 거부 · ${rw?.name ?: "보상"} 환불", now, Role.PARENT, refundKey, exId))
        return next.copyExchange(ex.copy(status = ExchangeStatus.REFUSED, refundTxId = refundKey, closedAt = now))
    }

    private fun FamilyState.copyExchange(ex: RewardRedemption) =
        copy(exchanges = exchanges.map { if (it.id == ex.id) ex else it })

    // ───────────────────────── 기능 1 · 약속(사용 규칙) 합의 (UC-03) ─────────────────────────

    /** 처음 약속(v1)처럼 아직 서명이 없는 현재 약정에 서명 */
    fun signCurrentAgreement(s: FamilyState, role: Role, imagePng: String?, now: Long): FamilyState {
        if (s.agreement.signedBy(role) != null) return s
        val sig = Signatures.create(role, s.agreement, imagePng, now)
        // 첫 약속에는 제안이 없다 (예전 상태에 남은 제안은 정리)
        val req = if (s.agreement.fullySigned) s.pendingRequest else null
        return s.copy(agreement = s.agreement.copy(signatures = s.agreement.signatures + sig), pendingRequest = req)
    }

    /**
     * 첫 약속 정하기 (두 사람 서명 전, 온보딩): 보호자가 직접 고친다. 제안이 아니라 현재 약속(v1)을 바로 바꾸고,
     * 내용이 바뀌면 이미 한 서명은 지운다(바뀐 내용에 다시 서명). 서명이 끝난 뒤에는 제안·합의로만 바꾼다.
     */
    fun setupAgreement(s: FamilyState, draft: AgreementVersion): FamilyState {
        if (s.agreement.fullySigned) throw DomainException("이미 두 사람이 서명한 약속이에요. 다시 제안해서 바꿔요")
        validate(draft)
        if (draft.sameRulesAs(s.agreement)) return s
        return s.copy(
            agreement = s.agreement.copy(dailyBaseTokens = draft.dailyBaseTokens, studyRewardRate = draft.studyRewardRate,
                appRules = draft.appRules, timeSlots = draft.timeSlots, signatures = emptyList()),
            pendingRequest = null,
        )
    }

    /** proposeRule(childId, rules): 합의 요청 «create» + 제안자 서명. 양쪽 서명 전에는 기존 약정 유지(1-6) */
    fun proposeAgreement(s: FamilyState, by: Role, draft: AgreementVersion, imagePng: String?, now: Long): FamilyState {
        if (!s.agreement.fullySigned) throw DomainException("첫 약속은 두 사람이 서명한 뒤에 다시 제안할 수 있어요")
        if (s.pendingRequest != null) throw DomainException("이미 서명을 기다리는 제안이 있어요")
        if (draft.sameRulesAs(s.agreement)) throw DomainException("바뀐 내용이 없어요")
        validate(draft)
        val proposal = draft.copy(version = s.agreement.version + 1, createdAt = now, signatures = emptyList())
        val req = ApprovalRequest(newId("ar_"), proposedBy = by, proposal = proposal,
            records = listOf(Signatures.create(by, proposal, imagePng, now)), createdAt = now)
        return s.copy(pendingRequest = req)
    }

    /** approve(requestId, version, signature): isFullyApproved() 이면 새 약정 버전 «create» (이전 버전 불변, 1-5) */
    fun signProposal(s: FamilyState, role: Role, imagePng: String?, now: Long, requestId: String? = null, version: Int? = null): FamilyState {
        val req = s.pendingRequest ?: throw DomainException("서명할 제안이 없어요")
        if (requestId != null && requestId != req.id) throw DomainException("이미 바뀐 제안이에요. 다시 확인해 주세요")
        if (version != null && version != req.version) throw DomainException("이미 바뀐 제안이에요. 다시 확인해 주세요")
        if (req.signedBy(role)) return s
        val signed = req.copy(records = req.records + Signatures.create(role, req.proposal, imagePng, now))
        if (!signed.isFullyApproved()) return s.copy(pendingRequest = signed)
        return s.copy(
            agreement = req.proposal.activate(signed.records, now),
            agreementHistory = (s.agreementHistory + s.agreement).takeLast(KEEP_HISTORY),
            pendingRequest = null,
        )
    }

    /** 제안 철회 / 상대가 거부 → close(거부). 기존 약정 유지 */
    fun withdrawProposal(s: FamilyState): FamilyState = s.copy(pendingRequest = null)

    /** 1-2 앱 배수 0/1/2/3배만 (3.5 거부) · 시간대 배수 1/2/3배 · 기본 토큰 0~1000 · 환산율 > 0 */
    fun validate(a: AgreementVersion) {
        if (a.dailyBaseTokens !in 0..1000) throw DomainException("하루 기본 토큰은 0~1000 사이예요")
        if (a.studyRewardRate <= 0) throw DomainException("공부 환산율은 0보다 커야 해요")
        if (a.appRules.any { it.multiplier !in Defaults.APP_OPTIONS }) throw DomainException("앱 배수는 0·1·2·3배 중에서 골라요")
        if (a.timeSlots.any { it.multiplier !in Defaults.SLOT_OPTIONS }) throw DomainException("시간대 배수는 1·2·3배 중에서 골라요")
    }

    // ───────────────────────── 관리 기기 (UC-04, D-170) ─────────────────────────

    /** registerDevice(childId, deviceId): 부모가 시작 → ManagedDevice «create» (대기) */
    fun registerDevice(s: FamilyState, now: Long): FamilyState {
        val d = s.device
        if (d != null && d.status == DeviceStatus.ACTIVE) return s
        if (d != null) return s
        return s.copy(device = ManagedDevice(deviceId = "", status = DeviceStatus.PENDING, requestedAt = now))
    }

    /**
     * reportPermission(deviceId, 결과): 자녀 폰이 권한 허용 결과 + 설치 앱 목록을 보고.
     * 권한 3개가 모두 허용되면 activate(), 아니면 대기 유지.
     */
    fun reportPermission(
        s: FamilyState, deviceId: String, usage: Boolean, accessibility: Boolean, overlay: Boolean,
        apps: List<DeviceApp>, now: Long,
    ): FamilyState {
        val d = s.device ?: throw DomainException("보호자가 먼저 관리 기기 등록을 시작해야 해요")
        if (d.deviceId.isNotEmpty() && d.deviceId != deviceId && d.status == DeviceStatus.ACTIVE)
            throw DomainException("이미 다른 기기가 관리 기기로 등록돼 있어요")
        var next = d.copy(deviceId = deviceId, usageAccess = usage, accessibility = accessibility, overlay = overlay)
        if (next.allGranted && next.status != DeviceStatus.ACTIVE) next = next.activate(now)
        val sortedApps = apps.distinctBy { it.packageName }.sortedBy { it.label }
        val out = s.copy(device = next, deviceApps = if (sortedApps.isEmpty()) s.deviceApps else sortedApps)
        return if (out == s) s else out
    }

    /** 자녀 폰이 가족에 연결되면 설치 앱 목록만 먼저 올린다 (관리 기기 등록 전, 약속에 넣을 앱 고르기용). 권한·등록 상태는 건드리지 않는다 */
    fun reportApps(s: FamilyState, apps: List<DeviceApp>): FamilyState {
        val sorted = apps.distinctBy { it.packageName }.sortedBy { it.label }
        if (sorted.isEmpty()) return s
        var next = if (sorted == s.deviceApps) s else s.copy(deviceApps = sorted)
        // 첫 약속(서명 전): 기본 약속 앱 중 자녀 폰에 실제로 깔린 앱만 남긴다. 나머지는 보호자가 [제한할 앱 추가하기]로 넣는다
        val a = next.agreement
        if (!a.fullySigned) {
            val installed = sorted.mapTo(HashSet()) { it.packageName }
            val kept = a.appRules.filter { it.packageName in installed }
            if (kept != a.appRules) next = next.copy(agreement = a.copy(appRules = kept, signatures = emptyList()))
        }
        return next
    }

    fun unregisterDevice(s: FamilyState): FamilyState = if (s.device == null) s else s.copy(device = null)

    /** DeviceCommand { commandType, osResult } 기록 — 최근 20건만 둔다 */
    fun recordDeviceCommand(s: FamilyState, cmd: DeviceCommand): FamilyState {
        if (s.deviceCommands.any { it.id == cmd.id }) return s
        return s.copy(deviceCommands = (s.deviceCommands + cmd).takeLast(KEEP_COMMANDS))
    }

    fun linkChild(s: FamilyState, childName: String?): FamilyState =
        s.copy(childLinked = true, childName = childName?.takeIf { it.isNotBlank() } ?: s.childName)

    // ───────────────────────── 구독 (UC-10, 결제는 가짜) ─────────────────────────

    fun setPlan(s: FamilyState, plan: Plan, now: Long): FamilyState = s.copy(
        subscription = s.subscription.copy(
            plan = plan,
            trialUntil = if (plan == Plan.TRIAL && s.subscription.trialUntil < now) now + 30 * TimeKeys.DAY_MS else s.subscription.trialUntil,
        )
    )

    // ───────────────────────── 보관 (Firestore 문서 1MB 한계 대응) ─────────────────────────

    /** 30일 지난 거래를 보관함으로 옮길 계획. 거래는 지우지 않고 보관함에 원본 그대로 옮긴다 */
    data class Compaction(val carryKey: String, val archived: List<TokenTransaction>, val cutoff: Long)

    fun compactionPlan(s: FamilyState, now: Long): Compaction? {
        val cut = now - KEEP_DAYS * TimeKeys.DAY_MS
        val old = s.transactions.filter { it.createdAt < cut && it.txType != TxType.CARRY_OVER }
        if (old.size < 50) return null
        return Compaction("carry-" + TimeKeys.dayKey(cut) + "-" + old.size, old, cut)
    }

    /** 보관함 쓰기가 끝난 뒤에만 실행: 옮긴 거래를 합계 1건(CARRY_OVER)으로 대신한다 — 잔액(합계)은 그대로 */
    fun applyCompaction(s: FamilyState, c: Compaction): FamilyState {
        if (isKeyUsed(s, c.carryKey)) return s
        val ids = c.archived.map { it.id }.toSet()
        val present = s.transactions.filter { it.id in ids }
        if (present.size != ids.size) return s // 그새 바뀜 → 다음 주기에 다시
        val carry = TokenTransaction(c.carryKey, TxType.CARRY_OVER, present.sumOf { it.amount },
            "보관함으로 옮긴 거래 ${present.size}건의 합계", c.cutoff - 1, idempotencyKey = c.carryKey)
        return s.copy(
            transactions = listOf(carry) + s.transactions.filter { it.id !in ids },
            usage = s.usage.filter { it.startedAt >= c.cutoff },
        )
    }

    // ───────────────────────── 보호자 전화번호 (WB-5 발견 · FR-TOK-07) ─────────────────────────

    /** 숫자·+만 남기고 9~15자리면 저장, 빈 값이면 지움 */
    fun setParentPhone(s: FamilyState, raw: String): FamilyState {
        val digits = raw.filter { it.isDigit() || it == '+' }
        val phone = when {
            digits.isEmpty() -> null
            digits.count(Char::isDigit) in 9..15 && digits.indexOf('+') <= 0 && digits.count { it == '+' } <= 1 -> digits
            else -> throw DomainException("전화번호를 확인해 주세요 (숫자 9~15자리)")
        }
        return if (phone == s.parentPhone) s else s.copy(parentPhone = phone)
    }

    // ───────────────────────── 사용 기록 하루 합계로 묶기 (스트레스 시험 S-01 · 가족 문서 1MiB 대응) ─────────────────────────

    /**
     * 1분 배치마다 사용 기록 1건 + 차감 거래 1건(약 0.5KB)이 가족 문서에 쌓여, 하루 60분 사용으로도 29일째 1MiB에 닿았다.
     * → 최근 7일(오늘 포함)은 1분 단위 원본으로 두고, 그 이전 날은
     *    · 사용 기록: (날짜, 앱)마다 1건 (사용 시간·토큰 합계) — 자녀 사용 보고서(날짜별·앱별 합계)는 그대로 나온다
     *    · 차감 거래: 날짜마다 1건 (합계) — 원본 거래는 보관함(ledgerArchive)에 그대로 옮긴다
     * 잔액(거래 합계)은 바뀌지 않는다. 기준일이 하루 단위라 하루에 한 번만 실행된다.
     */
    data class UsageRollup(
        val archiveKey: String,
        val cutoff: Long,
        val records: List<UsageRecord>,
        val debits: List<TokenTransaction>,
    )

    /**
     * 원본으로 두는 날 수 (오늘 포함). 기준서 UC-07 대안 흐름 3 「재연결 후 지연 정산 · 중복 차감 방지」:
     * 이 기간 안에 늦게 도착한 오프라인 배치는 원본 ID로 중복을 가려 정상 정산된다.
     * 7일 = 사용 보고서 기간(7일)과 같아, 보고서가 보는 날은 모두 원본이다.
     */
    const val USAGE_RAW_DAYS = 7

    fun usageRollupCutoff(now: Long): Long =
        TimeKeys.date(now).minusDays((USAGE_RAW_DAYS - 1).toLong()).atStartOfDay(java.time.ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli()

    fun usageRollupPlan(s: FamilyState, now: Long): UsageRollup? {
        val cut = usageRollupCutoff(now)
        val recs = s.usage.filter { it.startedAt < cut && !it.isDailyRollup }
        val debits = s.transactions.filter {
            it.txType == TxType.USAGE_DEBIT && it.createdAt < cut && !it.id.startsWith(DAILY_DEBIT_PREFIX)
        }
        if (recs.isEmpty() && debits.isEmpty()) return null
        return UsageRollup("usage-" + TimeKeys.dayKey(cut - 1) + "-" + debits.size, cut, recs, debits)
    }

    /** 보관함 쓰기가 끝난 뒤에만 실행. 그새 상태가 바뀌었으면 아무것도 안 한다(다음 주기에 다시) */
    fun applyUsageRollup(s: FamilyState, r: UsageRollup): FamilyState {
        val recIds = r.records.map { it.id }.toSet()
        val txIds = r.debits.map { it.id }.toSet()
        val presentRecs = s.usage.filter { it.id in recIds }
        val presentTx = s.transactions.filter { it.id in txIds }
        if (presentRecs.size != recIds.size || presentTx.size != txIds.size) return s
        if (recIds.isEmpty() && txIds.isEmpty()) return s

        // 사용 기록: (날짜, 앱)마다 1건. 이미 있는 합계 기록이 있으면 더한다
        val existing = s.usage.filter { it.isDailyRollup }.associateBy { it.id }.toMutableMap()
        presentRecs.groupBy { it.dayKey to it.packageName }.forEach { (k, l) ->
            val id = DAILY_USAGE_PREFIX + k.first + "-" + k.second
            val prev = existing[id]
            existing[id] = UsageRecord(
                id = id, packageName = k.second, label = l.first().label,
                startedAt = minOf(prev?.startedAt ?: Long.MAX_VALUE, l.minOf { it.startedAt }),
                endedAt = maxOf(prev?.endedAt ?: Long.MIN_VALUE, l.maxOf { it.endedAt }),
                seconds = (prev?.seconds ?: 0) + l.sumOf { it.seconds },
                tokens = (prev?.tokens ?: 0) + l.sumOf { it.tokens },
                dayKey = k.first, txId = null,
            )
        }
        val keptUsage = s.usage.filter { it.id !in recIds && !it.isDailyRollup }

        // 차감 거래: 날짜마다 1건
        val existingTx = s.transactions.filter { it.id.startsWith(DAILY_DEBIT_PREFIX) }.associateBy { it.id }.toMutableMap()
        presentTx.groupBy { TimeKeys.dayKey(it.createdAt) }.forEach { (day, l) ->
            val id = DAILY_DEBIT_PREFIX + day
            val prev = existingTx[id]
            val amount = (prev?.amount ?: 0) + l.sumOf { it.amount }
            existingTx[id] = TokenTransaction(id, TxType.USAGE_DEBIT, amount, "앱 사용 차감 · ${day} 하루 합계",
                maxOf(prev?.createdAt ?: Long.MIN_VALUE, l.maxOf { it.createdAt }), Role.CHILD, null, null, id)
        }
        val keptTx = s.transactions.filter { it.id !in txIds && !it.id.startsWith(DAILY_DEBIT_PREFIX) }

        return s.copy(
            usage = (existing.values + keptUsage).sortedBy { it.startedAt },
            transactions = (existingTx.values + keptTx).sortedBy { it.createdAt },
        )
    }

    const val MAX_STUDY_MINUTES = 24 * 60

    const val DAILY_USAGE_PREFIX = "day-"
    const val DAILY_DEBIT_PREFIX = "usage-day-"

    /** 비동기 워커가 주기적으로 실행하는 묶음 */
    fun housekeeping(s: FamilyState, now: Long): FamilyState = autoPayAllDue(grantDailyBase(s, now), now)

    // ───────────────────────── 시연용 (디버그 빌드에서만 화면에 노출) ─────────────────────────

    fun demoAdjust(s: FamilyState, delta: Int, now: Long): FamilyState {
        if (delta == 0) return s
        return postOnce(s, tx(TxType.DEMO_ADJUST, delta, if (delta > 0) "시연: 토큰 추가" else "시연: 토큰 빼기", now, null, newId("demo-")))
    }

    fun demoSetBalance(s: FamilyState, target: Int, now: Long) =
        demoAdjust(s, target.coerceAtLeast(0) - LedgerMath.balance(s), now)

    fun demoSetHour(s: FamilyState, hour: Int?) = s.copy(demo = s.demo.copy(hourOverride = hour))

    fun demoResetLlm(s: FamilyState) = s.copy(subscription = s.subscription.copy(weeklyLLMCount = 0))

    /** 24시간이 지났다고 치고 자동 지급 시각을 지금으로 당긴다 */
    fun demoExpireAutoPay(s: FamilyState, now: Long) = s.copy(submissions = s.submissions.map {
        if (it.waitingForParent) it.copy(autoPayDueAt = now) else it
    })

    fun demoReset(s: FamilyState, now: Long): FamilyState =
        Defaults.newFamily(s.familyId, s.parentName, s.childName, s.inviteCode, s.childLinked, now)
            .copy(revision = s.revision, deviceApps = s.deviceApps, device = s.device)
}
