package com.geolgo.app.infra

import android.content.Context
import com.geolgo.app.domain.Defaults
import com.geolgo.app.domain.DomainException
import com.geolgo.app.domain.FamilyState
import com.geolgo.app.domain.IClock
import com.geolgo.app.domain.IFamilyStore
import com.geolgo.app.domain.TokenTransaction
import com.geolgo.app.domain.newId
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * [브리지 구현자 ①] 스텁 저장소(StubLedgerStore) — 앱 내부 파일 family.json.
 * 한 폰에서 보호자/자녀 역할을 바꿔 가며 시연할 때 쓴다. 같은 프로세스 안에서 Mutex로 원자성 보장.
 */
class LocalFamilyStore(context: Context) : IFamilyStore {
    private val dir = context.filesDir
    private val file = File(dir, "family.json")
    private val photoDir = File(dir, "photos").apply { mkdirs() }
    private val mutex = Mutex()
    private val _state = MutableStateFlow<FamilyState?>(null)

    override val state: StateFlow<FamilyState?> = _state
    override val backendName = "기기 안 저장"

    /** 스텁은 서버가 없으니 기기 시각을 쓴다 (운영은 FirestoreFamilyStore 의 서버 시각) */
    override val clock = IClock { System.currentTimeMillis() }

    private val archiveDir = File(dir, "ledger_archive").apply { mkdirs() }

    private fun readFile(): FamilyState? =
        runCatching { if (file.exists()) JsonCodec.fromJson(file.readText()) else null }.getOrNull()

    private fun writeFile(s: FamilyState) {
        val tmp = File(dir, "family.json.tmp")
        tmp.writeText(JsonCodec.toJson(s))
        tmp.renameTo(file)
    }

    override fun attach(familyId: String?) {
        _state.value = if (familyId == null) null else readFile()?.takeIf { it.familyId == familyId }
    }

    override suspend fun update(command: (FamilyState) -> FamilyState): FamilyState = mutex.withLock {
        val cur = _state.value ?: throw DomainException("가족 정보가 아직 없어요")
        val next = command(cur)
        if (next === cur) return@withLock cur
        val saved = next.copy(revision = cur.revision + 1)
        withContext(Dispatchers.IO) { writeFile(saved) }
        _state.value = saved
        saved
    }

    override suspend fun archiveTransactions(key: String, txs: List<TokenTransaction>) = withContext(Dispatchers.IO) {
        File(archiveDir, "$key.json").writeText(JsonCodec.json.encodeToString(ListSerializer(TokenTransaction.serializer()), txs))
    }

    override suspend fun createFamily(parentName: String, childName: String, childLinked: Boolean): FamilyState =
        mutex.withLock {
            val s = Defaults.newFamily(newId("fam_"), parentName, childName, InviteCodes.random(), childLinked,
                System.currentTimeMillis())
            withContext(Dispatchers.IO) { writeFile(s) }
            _state.value = s
            s
        }

    override suspend fun findFamilyByInvite(code: String): String? =
        readFile()?.takeIf { it.inviteCode == code }?.familyId

    override suspend fun putPhoto(submissionId: String, jpeg: ByteArray) = withContext(Dispatchers.IO) {
        File(photoDir, "$submissionId.jpg").writeBytes(jpeg)
    }

    override suspend fun getPhoto(submissionId: String): ByteArray? = withContext(Dispatchers.IO) {
        File(photoDir, "$submissionId.jpg").takeIf { it.exists() }?.readBytes()
    }
}

/**
 * 초대 코드 6자리. [보안 시험] 예전에는 kotlin.random(예측 가능한 의사난수)이었다
 * → 암호학적 난수(SecureRandom)로 바꾼다. 자릿수(6자리 숫자, 90만 가지)는 화면·안내문과 맞춰 그대로 둔다.
 */
object InviteCodes {
    private val rng = java.security.SecureRandom()
    fun random(): String = (100000 + rng.nextInt(900000)).toString()
}
