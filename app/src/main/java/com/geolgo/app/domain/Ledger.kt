package com.geolgo.app.domain

import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.math.floor

/** 날짜 키 — 한국 시간(KST) 기준 */
object TimeKeys {
    private val zone: ZoneId = ZoneId.of("Asia/Seoul")
    fun date(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    fun dayKey(ms: Long): String = date(ms).toString()                       // 2026-11-23
    fun weekKey(ms: Long): String = date(ms).with(DayOfWeek.MONDAY).toString() // 그 주 월요일
    fun hourOf(ms: Long): Int = Instant.ofEpochMilli(ms).atZone(zone).hour

    /** 오늘을 마지막으로 하는 n일의 날짜 키 (오래된 날 → 오늘) */
    fun lastDays(now: Long, n: Int = 7): List<LocalDate> {
        val today = date(now)
        return (n - 1 downTo 0).map { today.minusDays(it.toLong()) }
    }

    const val HOUR_MS = 3_600_000L
    const val DAY_MS = 24 * HOUR_MS
}

fun newId(prefix: String = ""): String = prefix + UUID.randomUUID().toString().replace("-", "").take(12)

/**
 * 원장 계산 규칙(읽기 전용). 잔액은 저장하지 않고 거래 합계로 계산한다.
 */
object LedgerMath {
    fun balance(s: FamilyState): Int = s.transactions.sumOf { it.amount }

    fun currentHour(s: FamilyState, now: Long): Int = s.demo.hourOverride ?: TimeKeys.hourOf(now)

    /** 1분당 차감 토큰 = 앱 배수 × 시간대 배수 (AgreementVersion.getMultiplier). 약속에 없는 앱은 0 */
    fun costPerMinute(a: AgreementVersion, pkg: String?, hour: Int): Double = a.getMultiplier(pkg, hour).toDouble()

    /** 잔액 경고 기준 (PPT UC-07 4단계 · AD-07): 1~3이면 경고, 0 이하면 차단 */
    const val LOW_BALANCE = 3
    fun isLow(balance: Int) = balance in 1..LOW_BALANCE
    fun isBlocked(balance: Int) = balance <= 0

    data class DayStats(
        val tokens: Int,
        val seconds: Int,
        /** 앱 라벨 → (초, 토큰) */
        val perApp: Map<String, Pair<Int, Int>>,
    ) {
        val minutes: Int get() = seconds / 60
    }

    fun dayStats(s: FamilyState, dayKey: String): DayStats {
        val recs = s.usage.filter { it.dayKey == dayKey }
        val per = recs.groupBy { it.label }.mapValues { (_, l) -> l.sumOf { it.seconds } to l.sumOf { it.tokens } }
        return DayStats(recs.sumOf { it.tokens }, recs.sumOf { it.seconds }, per)
    }

    fun today(s: FamilyState, now: Long) = dayStats(s, TimeKeys.dayKey(now))

    /** 환산 미리보기(D-164): 토큰 n개로 이 앱을 이 시간대에 몇 분 쓸 수 있나 */
    fun minutesFor(tokens: Int, a: AgreementVersion, rule: AppRule, slot: TimeSlotRule): Int? {
        val c = rule.multiplier * slot.multiplier
        return if (c <= 0) null else floor(tokens / c).toInt()
    }

    fun studyReward(minutes: Int, rate: Double): Int = floor(minutes * rate).toInt()

    /**
     * 선지급 A = T ÷ 2, 올림 (예: T = 31 → A = 16, 승인 시 +15).
     * [E04 수정] `(T + 1) / 2` 는 T = Int.MAX_VALUE 에서 오버플로해 음수가 됐다 → 나눈 뒤 나머지를 더한다.
     */
    fun advanceOf(reward: Int): Int = reward / 2 + reward % 2
}

/** 서명 기록 만들기 — signatureHash = SHA-256(역할|약정 내용|시각|서명 이미지) */
object Signatures {
    fun create(role: Role, agreement: AgreementVersion, imagePngBase64: String?, now: Long): Signature {
        val payload = buildString {
            append(role.name).append('|').append(agreement.version).append('|')
            append(agreement.dailyBaseTokens).append('|').append(agreement.studyRewardRate).append('|')
            agreement.appRules.forEach { append(it.packageName).append('=').append(it.multiplier).append(';') }
            agreement.timeSlots.forEach { append(it.id).append('=').append(it.multiplier).append(';') }
            append('|').append(now).append('|').append(imagePngBase64 ?: "")
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return Signature(role, now, hash, imagePngBase64)
    }
}

/** 처음 가족을 만들 때의 기본값 — 프로토타입 v3와 같은 앱·배수 */
object Defaults {
    val APP_OPTIONS = listOf(0.0, 1.0, 2.0, 3.0)
    val SLOT_OPTIONS = listOf(1.0, 2.0, 3.0)
    val RATE_OPTIONS = listOf(0.5, 1.0, 2.0)
    val BASE_OPTIONS = listOf(0, 30, 60, 90, 120)

    /** 관리 대상에서 항상 빼는 앱(전화·설정 등). 걸고 자신은 서비스에서 따로 뺀다 */
    val ALWAYS_EXCLUDED = setOf(
        "com.android.settings", "com.android.systemui", "com.android.phone", "com.android.dialer",
        "com.google.android.dialer", "com.samsung.android.dialer", "com.android.emergency",
        "com.sec.android.app.launcher", "com.google.android.apps.nexuslauncher", "com.android.launcher3",
        "com.android.vending", "com.google.android.permissioncontroller", "com.android.permissioncontroller",
        // 기본 문자 앱은 토큰이 0이어도 항상 가능해야 한다 (FR-TOK-07)
        "com.samsung.android.messaging", "com.google.android.apps.messaging",
        "com.android.mms", "com.android.messaging",
        // [WB-5] 제조사 문자 앱 · 연락처 — 기기 기본 문자 앱은 감시 서비스가 Telephony 로 한 번 더 확인한다
        "com.lge.message", "com.android.contacts", "com.samsung.android.contacts", "com.google.android.contacts",
    )

    fun appRules(): List<AppRule> = listOf(
        AppRule("com.google.android.youtube", "유튜브", AppCategory.VIDEO, 2.0, 0xFFE5484D),
        AppRule("com.instagram.android", "인스타그램", AppCategory.SHORT_FORM, 3.0, 0xFFC2418A),
        AppRule("com.kakao.talk", "카카오톡", AppCategory.MESSENGER, 1.0, 0xFFD9A400),
        AppRule("com.supercell.brawlstars", "브롤스타즈", AppCategory.GAME, 2.0, 0xFF3E63DD),
        AppRule("com.nhn.android.webtoon", "네이버 웹툰", AppCategory.COMIC, 2.0, 0xFF2E9E6A),
        AppRule("com.duolingo", "듀오링고", AppCategory.STUDY, 0.0, 0xFF0D74CE),
    )

    fun timeSlots(): List<TimeSlotRule> = listOf(
        TimeSlotRule("day", "낮", 6, 15, 1.0),
        TimeSlotRule("after", "방과 후", 15, 22, 1.0),
        TimeSlotRule("night", "밤", 22, 6, 2.0),
    )

    fun agreement(now: Long) = AgreementVersion(
        version = 1, dailyBaseTokens = 60, studyRewardRate = 1.0,
        appRules = appRules(), timeSlots = timeSlots(), createdAt = now,
    )

    fun rewards(now: Long): List<RewardItem> = listOf(
        RewardItem(newId("rw_"), "주말에 같이 영화 보기", 150, "movie", RewardStatus.ACTIVE, Role.PARENT, now),
        RewardItem(newId("rw_"), "원하는 책 한 권", 200, "book", RewardStatus.ACTIVE, Role.PARENT, now),
        RewardItem(newId("rw_"), "치킨 시켜 먹기", 300, "chicken", RewardStatus.ACTIVE, Role.PARENT, now),
        RewardItem(newId("rw_"), "놀이공원 가기", 800, "park", RewardStatus.ACTIVE, Role.PARENT, now),
    )

    fun newFamily(familyId: String, parentName: String, childName: String, inviteCode: String,
                  childLinked: Boolean, now: Long) = FamilyState(
        familyId = familyId,
        parentName = parentName.ifBlank { "엄마" },
        childName = childName.ifBlank { "하윤" },
        inviteCode = inviteCode,
        childLinked = childLinked,
        createdAt = now,
        agreement = agreement(now),
        subscription = Subscription(Plan.TRIAL, trialUntil = now + 30 * TimeKeys.DAY_MS),
        rewards = rewards(now),
    )

    fun colorFor(pkg: String): Long {
        val palette = listOf(0xFFE5484D, 0xFFC2418A, 0xFFD9A400, 0xFF3E63DD, 0xFF2E9E6A, 0xFF0D74CE, 0xFF8E4EC6, 0xFFE8743B)
        return palette[Math.floorMod(pkg.hashCode(), palette.size)]
    }
}
