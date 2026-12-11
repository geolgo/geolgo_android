package com.geolgo.app.device

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.CardGiftcard
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.LocalHospital
import androidx.compose.material.icons.rounded.Favorite
import com.geolgo.app.ui.components.IconText
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geolgo.app.domain.LedgerMath
import com.geolgo.app.domain.RewardStatus
import com.geolgo.app.infra.AppContainer
import com.geolgo.app.infra.LocalPolicyCache
import com.geolgo.app.ui.components.BtnStyle
import com.geolgo.app.ui.components.Pinky
import com.geolgo.app.ui.components.GButton
import com.geolgo.app.ui.components.Mood
import com.geolgo.app.ui.components.fmtMin
import com.geolgo.app.ui.components.fmtNum
import com.geolgo.app.ui.components.rich
import com.geolgo.app.ui.theme.G
import com.geolgo.app.ui.theme.GelgoTheme
import kotlinx.coroutines.delay

private val NightBrush = Brush.verticalGradient(listOf(Color(0xFF08184F), Color(0xFF0E2470), Color(0xFF1D3A8F)))

/** 잔액 0 이하 → 관리 앱 위에 뜨는 차단 화면. 금지가 아니라 "공부해서 토큰 벌러 가기" 회유. 112·119·보호자 전화는 항상 가능(5-5) */
class LockActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContainer.init(this)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { DeviceControl.goHome(this@LockActivity); finish() }
        })
        setContent { GelgoTheme { LockContent() } }
    }

    @Composable
    private fun LockContent() {
        val s by AppContainer.store.state.collectAsState()
        val st = s
        val bal = st?.let(LedgerMath::balance) ?: 0
        Column(
            Modifier.fillMaxSize().background(NightBrush).verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(12.dp))
            Pinky(if (bal > 0) Mood.CHEER else Mood.SLEEPY, 130.dp)
            if (bal > 0) {
                Text("토큰이 생겼어요!", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
                Text("지금 ${bal}토큰이 있어요. 다시 쓸 수 있어요.", color = Color(0xFFC9D3F4), fontSize = 15.sp, modifier = Modifier.padding(8.dp))
                GButton("좋아요", { finish() }, Modifier.fillMaxWidth(), BtnStyle.YELLOW)
                return@Column
            }
            Text("오늘 토큰을 다 썼어요", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
            if (bal < 0) Text("지금 잔액 ${bal}토큰 · 먼저 받은 토큰을 돌려줘서 0보다 적어요. 공부 보상이 들어오면 먼저 메워져요.",
                color = Color(0xFFC9D3F4), fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
            Box(Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White.copy(alpha = .1f)).padding(14.dp)) {
                Column {
                    Text("핑키", color = G.ButterD, fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
                    Text(rich("약속한 만큼 잘 썼어! 앱은 나랑 같이 잠깐 쉬자.\n**공부로 토큰을 벌면** 바로 다시 열 수 있어.", G.Butter),
                        color = Color.White, fontSize = 15.sp, lineHeight = 22.sp)
                }
            }
            if (st != null) {
                val rate = st.agreement.studyRewardRate
                val hour = LedgerMath.currentHour(st, System.currentTimeMillis())
                val fav = st.agreement.appRules.filter { it.multiplier > 0 }.maxByOrNull { it.multiplier }
                val cpm = fav?.let { LedgerMath.costPerMinute(st.agreement, it.packageName, hour) }?.coerceAtLeast(1.0) ?: 1.0
                val reward = st.rewards.filter { it.status == RewardStatus.ACTIVE }.minByOrNull { it.cost }
                Column(Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White.copy(alpha = .08f)).padding(14.dp)) {
                    listOf(30, 60).forEach { m ->
                        val e = LedgerMath.studyReward(m, rate)
                        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                            IconText(Icons.AutoMirrored.Rounded.MenuBook, "${fmtMin(m)} 공부하면", TextStyle(color = Color(0xFFC9D3F4), fontSize = 14.sp), Modifier.weight(1f))
                            Text("+$e 토큰" + (fav?.let { " → ${it.label} 약 ${(e / cpm).toInt()}분" } ?: ""),
                                color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    if (reward != null) Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                        IconText(Icons.Rounded.CardGiftcard, "다음 보상", TextStyle(color = Color(0xFFC9D3F4), fontSize = 14.sp), Modifier.weight(1f))
                        Text("${reward.name} · ${reward.cost}토큰", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            GButton("공부해서 토큰 벌러 가기", { DeviceControl.openGelgo(this@LockActivity, "study"); finish() }, Modifier.fillMaxWidth(), BtnStyle.YELLOW, icon = Icons.AutoMirrored.Rounded.MenuBook)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GButton("걸고 홈으로", { DeviceControl.openGelgo(this@LockActivity); finish() }, Modifier.weight(1f), BtnStyle.GHOST)
                GButton("홈 화면으로", { DeviceControl.goHome(this@LockActivity); finish() }, Modifier.weight(1f), BtnStyle.GHOST)
            }
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EmergencyBtn(Modifier.weight(1f), Icons.Rounded.Call, "112") { DeviceControl.dial(this@LockActivity, "112") }
                EmergencyBtn(Modifier.weight(1f), Icons.Rounded.LocalHospital, "119") { DeviceControl.dial(this@LockActivity, "119") }
                EmergencyBtn(Modifier.weight(1f), Icons.Rounded.Favorite, st?.parentName ?: "보호자") { DeviceControl.dial(this@LockActivity, st?.parentPhone) }
            }
        }
    }

    @Composable
    private fun EmergencyBtn(modifier: Modifier, icon: ImageVector, text: String, onClick: () -> Unit) {
        Column(
            modifier.clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = .1f)).clickable(onClick = onClick).padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(icon, null, tint = Color.White, modifier = Modifier.size(20.dp))
            Text(text, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text("항상 가능", color = Color(0xFF9FB0E0), fontSize = 11.sp)
        }
    }

    companion object {
        fun intent(ctx: Context) = Intent(ctx, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** 고차감 앱(앱 배수 ×2 이상)을 새로 열 때 3초 고뇌 팝업 — 3초 동안 [진입하기] 비활성 (5-3) */
class PauseActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContainer.init(this)
        val pkg = intent.getStringExtra(EXTRA_PKG) ?: return finish()
        val label = intent.getStringExtra(EXTRA_LABEL) ?: "앱"
        val cost = intent.getDoubleExtra(EXTRA_COST, 1.0)
        val bal = intent.getIntExtra(EXTRA_BAL, 0)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { DeviceControl.goHome(this@PauseActivity); finish() }
        })
        setContent { GelgoTheme { PauseContent(pkg, label, cost, bal) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    @Composable
    private fun PauseContent(pkg: String, label: String, cost: Double, bal: Int) {
        var left by remember { mutableIntStateOf(3) }
        var saved by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { while (left > 0) { delay(1000); left-- } }
        Column(
            Modifier.fillMaxSize().background(NightBrush).padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            if (saved == 1) {
                Pinky(Mood.CHEER, 130.dp)
                Text("멋져! 토큰을 지켰어", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
                Text("스스로 멈춘 건 정말 대단한 거야. 지금 ${bal}토큰 그대로 있어!", color = Color(0xFFC9D3F4), fontSize = 15.sp,
                    textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 12.dp))
                GButton("고마워 핑키", { DeviceControl.goHome(this@PauseActivity); finish() }, Modifier.fillMaxWidth(), BtnStyle.YELLOW)
                return@Column
            }
            Box(contentAlignment = Alignment.TopEnd) {
                Pinky(Mood.THINK, 130.dp)
                Text(if (left > 0) "$left" else "✓", color = G.Navy, fontWeight = FontWeight.ExtraBold, fontSize = 24.sp,
                    modifier = Modifier.clip(RoundedCornerShape(99.dp)).background(G.Butter).padding(horizontal = 12.dp, vertical = 2.dp))
            }
            Text("잠깐! 정말 ${label}을(를) 열까?", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold,
                textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp))
            Text(rich("지금은 분당 **${fmtNum(cost)}토큰**이 빠져요.\n남은 토큰 ${bal}개면 약 **${(bal / cost).toInt()}분** 쓸 수 있어요.", G.Butter),
                color = Color(0xFFC9D3F4), fontSize = 15.sp, textAlign = TextAlign.Center, lineHeight = 22.sp,
                modifier = Modifier.padding(vertical = 14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GButton("안 쓸래요", { saved = 1 }, Modifier.weight(1f), BtnStyle.GHOST)
                GButton(if (left > 0) "${left}초만 생각해요…" else "그래도 쓸래요", {
                    LocalPolicyCache.confirm(pkg)
                    finish()
                }, Modifier.weight(1f), BtnStyle.YELLOW, enabled = left == 0)
            }
        }
    }

    companion object {
        private const val EXTRA_PKG = "pkg"
        private const val EXTRA_LABEL = "label"
        private const val EXTRA_COST = "cost"
        private const val EXTRA_BAL = "bal"

        fun intent(ctx: Context, pkg: String, label: String, cost: Double, balance: Int) =
            Intent(ctx, PauseActivity::class.java)
                .putExtra(EXTRA_PKG, pkg).putExtra(EXTRA_LABEL, label)
                .putExtra(EXTRA_COST, cost).putExtra(EXTRA_BAL, balance)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}


/** 잔액 1~3토큰 경고 팝업 (PPT UC-07 4단계 · AD-07 [1~3]) — 3초 팝업·차단 화면과 같은 오버레이 수단 */
class WarnActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContainer.init(this)
        val bal = intent.getIntExtra(EXTRA_BAL, 0)
        setContent {
            GelgoTheme {
                Column(
                    Modifier.fillMaxSize().background(NightBrush).padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                ) {
                    Pinky(Mood.WORRY, 120.dp)
                    Text("토큰이 ${bal}개 남았어요", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold,
                        modifier = Modifier.padding(top = 10.dp))
                    Text("다 쓰면 약속한 앱이 잠겨요. 꼭 필요한 것만 쓰고, 공부하면 다시 벌 수 있어요.",
                        color = Color(0xFFC9D3F4), fontSize = 15.sp, textAlign = TextAlign.Center, lineHeight = 22.sp,
                        modifier = Modifier.padding(vertical = 14.dp))
                    GButton("알겠어요", { finish() }, Modifier.fillMaxWidth(), BtnStyle.YELLOW)
                    Spacer(Modifier.height(8.dp))
                    GButton("공부하러 가기", { DeviceControl.openGelgo(this@WarnActivity, "study"); finish() },
                        Modifier.fillMaxWidth(), BtnStyle.GHOST, icon = Icons.AutoMirrored.Rounded.MenuBook)
                }
            }
        }
    }

    companion object {
        private const val EXTRA_BAL = "bal"
        fun intent(ctx: Context, balance: Int) = Intent(ctx, WarnActivity::class.java)
            .putExtra(EXTRA_BAL, balance).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
