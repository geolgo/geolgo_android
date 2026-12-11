package com.geolgo.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.geolgo.app.device.DeviceControl
import com.geolgo.app.device.LockActivity
import com.geolgo.app.domain.Josa
import com.geolgo.app.domain.DeviceStatus
import com.geolgo.app.domain.FamilyState
import com.geolgo.app.domain.LedgerMath
import com.geolgo.app.domain.Plan
import com.geolgo.app.domain.Role
import com.geolgo.app.domain.Subscription
import com.geolgo.app.infra.AppContainer
import com.geolgo.app.ui.GelgoViewModel
import com.geolgo.app.ui.ScreenColumn
import com.geolgo.app.ui.components.BtnStyle
import com.geolgo.app.ui.components.ChoiceChips
import com.geolgo.app.ui.components.GButton
import com.geolgo.app.ui.components.GCard
import com.geolgo.app.ui.components.SectionTitle
import com.geolgo.app.ui.components.Tag
import com.geolgo.app.ui.components.TagKind
import com.geolgo.app.ui.theme.GText
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 설정 — 관리 기기 권한(UC-04), 구독(UC-10), 시연 도구 */
@Composable
fun SettingsScreen(vm: GelgoViewModel, s: FamilyState, role: Role, onClose: () -> Unit) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    var queue by remember { mutableIntStateOf(0) }
    LaunchedEffect(refresh) { queue = vm.offlineQueueSize() }

    val usageOk = remember(refresh) { DeviceControl.hasUsageAccess() }
    val overlayOk = remember(refresh) { DeviceControl.canDrawOverlays(context) }
    val accessOk = remember(refresh) { DeviceControl.hasAccessibility(context) }
    val allOk = usageOk && accessOk && overlayOk
    // 권한 화면에서 돌아오면 보호자에게 결과를 보고한다 (reportPermission)
    LaunchedEffect(refresh) { if (role == Role.CHILD && s.device != null) vm.reportPermission(quiet = true) }
    val notifyOk = remember(refresh) { DeviceControl.canNotify(context) }
    var monitorOn by remember(refresh) { mutableStateOf(AppContainer.session.monitorEnabled) }
    val now = vm.clockNow()
    var wizardOpen by remember { mutableStateOf(false) }
    if (wizardOpen) PermissionWizard(vm) { wizardOpen = false; refresh++ }

    ScreenColumn {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GButton("‹ 돌아가기", onClose, style = BtnStyle.LINE, small = true)
        }
        Text("설정", style = GText.display, modifier = Modifier.padding(top = 10.dp))

        SectionTitle("내 정보")
        GCard {
            InfoRow("이 폰", if (role == Role.PARENT) "보호자 · ${s.parentName}" else "자녀 · ${s.childName}")
            InfoRow("저장 방식", vm.backendName)
            InfoRow("가족", s.familyId.take(12))
            if (role == Role.PARENT || !vm.isFirebase) InfoRow("초대 코드", s.inviteCode)
            InfoRow("자녀폰 연결", if (s.childLinked) "연결됨" else "연결 전")
        }

        // 잠금 화면 [보호자 전화] 버튼이 거는 번호 (FR-TOK-07)
        if (role == Role.PARENT) {
            SectionTitle("보호자 전화번호", "잠금 화면에서 자녀가 바로 걸 수 있어요")
            GCard {
                var phone by remember(s.parentPhone) { mutableStateOf(s.parentPhone ?: "") }
                OutlinedTextField(phone, { v -> phone = v.filter { it.isDigit() || it == '+' || it == '-' }.take(20) },
                    label = { Text("예: 010-1234-5678") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                GButton("저장", { vm.setParentPhone(phone) }, Modifier.fillMaxWidth(), small = true,
                    enabled = phone.filter(Char::isDigit) != (s.parentPhone ?: "").filter(Char::isDigit))
                if (s.parentPhone == null) Text("번호가 없으면 잠금 화면에서 전화 앱만 열려요", style = GText.tiny, modifier = Modifier.padding(top = 6.dp))
            }
        }

        if (vm.demoEnabled || !vm.isFirebase) {
            SectionTitle("화면 바꾸기", "폰 1대 시연용")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GButton("보호자 화면", { vm.setRole(Role.PARENT); onClose() }, Modifier.weight(1f),
                    if (role == Role.PARENT) BtnStyle.PRIMARY else BtnStyle.LINE)
                GButton("자녀 화면", { vm.setRole(Role.CHILD); onClose() }, Modifier.weight(1f),
                    if (role == Role.CHILD) BtnStyle.PRIMARY else BtnStyle.LINE)
            }
            if (vm.isFirebase) Text("두 폰으로 시연할 때는 각 폰의 역할을 그대로 두세요.", style = GText.tiny, modifier = Modifier.padding(top = 6.dp))
        }

        if (role == Role.CHILD) {
            SectionTitle("이 폰을 관리 기기로", "UC-04 · 권한 3개")
            GCard {
                val d = s.device
                when {
                    d == null -> Text("보호자가 관리 기기 등록을 시작하면 여기서 권한을 허용해요. (보호자 홈 → 관리 기기 등록 시작)", style = GText.small)
                    d.status == DeviceStatus.PENDING -> Text("${Josa.pick(s.parentName, "이", "가")} 이 폰을 관리 기기로 등록하려고 해요. 아래 권한 3개를 허용해 주세요.", style = GText.small)
                    else -> Text("관리 기기로 등록됐어요. 약속에 있는 앱을 쓰면 토큰이 1분마다 빠지고, 다 쓰면 차단 화면이 떠요.", style = GText.small)
                }
                Spacer(Modifier.height(8.dp))
                if (d != null && !allOk) {
                    GButton("권한 한 번에 허용하기", { wizardOpen = true }, Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                }
                PermRow("① 사용 정보 접근", usageOk) { DeviceControl.openUsageAccessSettings(context) }
                PermRow("② 접근성 (앱 전환 감지 · 홈 복귀)", accessOk) { DeviceControl.openAccessibilitySettings(context) }
                PermRow("③ 다른 앱 위에 표시", overlayOk) { DeviceControl.openOverlaySettings(context) }
                PermRow("알림 (선택)", notifyOk, null)
                Text("기기 관리자 권한은 받지 않아요. 접근성은 앱이 바뀌는 순간만 알아채고, 화면 내용은 읽지 않아요.",
                    style = GText.tiny, modifier = Modifier.padding(top = 4.dp))
                Spacer(Modifier.height(8.dp))
                if (monitorOn) {
                    GButton("감시 끄기", { DeviceControl.stopMonitor(context); monitorOn = false }, Modifier.fillMaxWidth(), BtnStyle.LINE)
                } else {
                    GButton("감시 켜기", {
                        DeviceControl.startMonitor(context); vm.reportPermission(); monitorOn = true
                        vm.toast("이제 약속을 지키고 있어요")
                    }, Modifier.fillMaxWidth(), enabled = d != null && allOk)
                    if (d != null && !allOk) Text("권한 3개를 모두 허용해야 켤 수 있어요", style = GText.tiny, modifier = Modifier.padding(top = 4.dp))
                }
                Text("전송 대기 중인 사용 기록 ${queue}건 (오프라인이면 쌓였다가 다시 보내요)", style = GText.tiny, modifier = Modifier.padding(top = 8.dp))
            }
        }

        SectionTitle("구독", "UC-10 · 결제는 가짜")
        GCard {
            ChoiceChips(Plan.entries.toList(), s.subscription.plan, { it.label }) { vm.setPlan(it) }
            Spacer(Modifier.height(8.dp))
            val sub = s.subscription
            Text(
                when (sub.plan) {
                    Plan.PAID -> "AI 확인 무제한"
                    Plan.TRIAL -> "이번 주 AI 확인 ${sub.usedThisWeek(now)} / ${Subscription.TRIAL_WEEKLY_LIMIT}회 · 체험 " +
                        SimpleDateFormat("M월 d일", Locale.KOREA).format(Date(sub.trialUntil)) + "까지"
                    Plan.NONE -> "AI 확인 없음 · 부모님이 직접 확인"
                }, style = GText.small,
            )
        }

        if (vm.demoEnabled) {
        SectionTitle("시연 도구", "디버그 빌드에서만")
        GCard {
            Text("가상 시각 (시간대 배수 확인)", style = GText.bodyBold)
            Spacer(Modifier.height(6.dp))
            val hours = listOf<Int?>(null, 8, 10, 17, 23)
            ChoiceChips(hours, s.demo.hourOverride, { it?.let { h -> "${h}시" } ?: "실제 시각" }) { vm.demoHour(it) }
            Text("지금 적용: ${s.agreement.slotAt(LedgerMath.currentHour(s, now)).label} 시간", style = GText.tiny,
                modifier = Modifier.padding(top = 4.dp))

            Spacer(Modifier.height(14.dp))
            Text("토큰 (지금 ${LedgerMath.balance(s)})", style = GText.bodyBold)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                GButton("+10", { vm.demoAdd(10) }, Modifier.weight(1f), BtnStyle.YELLOW, small = true)
                GButton("+50", { vm.demoAdd(50) }, Modifier.weight(1f), BtnStyle.YELLOW, small = true)
                GButton("6으로", { vm.demoSetBalance(6) }, Modifier.weight(1f), BtnStyle.LINE, small = true)
                GButton("0으로", { vm.demoSetBalance(0) }, Modifier.weight(1f), BtnStyle.LINE, small = true)
            }

            Spacer(Modifier.height(14.dp))
            Text("흐름 바로 보기", style = GText.bodyBold)
            Spacer(Modifier.height(6.dp))
            val paid = s.agreement.appRules.firstOrNull { it.multiplier > 0 }
            DemoBtn("가상 사용 10분 기록" + (paid?.let { " (${it.label})" } ?: "")) {
                paid?.let { vm.demoUsage10(it.packageName, it.label) }
            }
            DemoBtn("AI 확인 횟수 초기화") { vm.demoResetLlm() }
            DemoBtn("24시간 지났다고 치기 (자동 지급)") { vm.demoExpire24h() }
            DemoBtn("잠금 화면 바로 보기") { context.startActivity(LockActivity.intent(context)) }
            DemoBtn("처음 상태로 (가족 정보 유지)") { vm.demoReset() }
        }
        }

        SectionTitle("연결 해제")
        GButton("이 폰에서 가족 연결 끊기", { vm.leaveFamily() }, Modifier.fillMaxWidth(), BtnStyle.RED)
        Text("기기 안 저장 모드에서는 데이터 파일은 남아 있어 같은 기기에서 다시 만들면 새 가족이 생겨요.",
            style = GText.tiny, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun InfoRow(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text(k, style = GText.small, modifier = Modifier.weight(1f))
        Text(v, style = GText.bodyBold)
    }
}

@Composable
private fun PermRow(label: String, ok: Boolean, onOpen: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = GText.bodyBold, modifier = Modifier.weight(1f))
        if (ok) Tag("허용됨", TagKind.GREEN)
        else if (onOpen != null) GButton("켜기", onOpen, style = BtnStyle.PRIMARY, small = true)
        else Tag("꺼짐", TagKind.ORANGE)
    }
}

@Composable
private fun DemoBtn(text: String, onClick: () -> Unit) {
    Column(Modifier.padding(bottom = 6.dp)) { GButton(text, onClick, Modifier.fillMaxWidth(), BtnStyle.GHOST, small = true) }
}
