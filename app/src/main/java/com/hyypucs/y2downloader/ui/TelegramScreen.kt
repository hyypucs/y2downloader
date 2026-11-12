package com.hyypucs.y2downloader.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hyypucs.y2downloader.telegram.TelegramClient
import com.hyypucs.y2downloader.telegram.TelegramPrefs

/**
 * Telegram setup and login, in-app: the owner first stores the
 * app's own api_id / api_hash (issued at my.telegram.org), then logs
 * in with their phone number through TDLib's authorization states.
 * Codes and passwords go straight to TDLib — the app never stores
 * them; the session itself lives in TDLib's database on the device.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelegramScreen(
    vm: MainViewModel,
    onBack: () -> Unit,
    onShowLicenses: () -> Unit,
) {
    val auth by vm.telegramAuth.collectAsStateWithLifecycle()
    val notice by vm.telegramNotice.collectAsStateWithLifecycle()
    val context = LocalContext.current
    BackHandler { onBack() }

    var editingKeys by rememberSaveable { mutableStateOf(false) }
    val hasKeys = remember(auth, editingKeys) {
        TelegramPrefs.apiKeys(context) != null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("텔레그램") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            val showKeyForm = editingKeys || !hasKeys ||
                auth is TelegramClient.AuthState.NotConfigured
            if (showKeyForm) {
                ApiKeyForm(
                    vm = vm,
                    canCancel = hasKeys,
                    onDone = { editingKeys = false },
                )
            } else {
                when (val state = auth) {
                    is TelegramClient.AuthState.Starting,
                    is TelegramClient.AuthState.LoggingOut,
                    -> {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(top = 12.dp),
                        ) {
                            CircularProgressIndicator()
                            Text(
                                if (state is TelegramClient.AuthState.LoggingOut) {
                                    "로그아웃 중…"
                                } else {
                                    "텔레그램에 연결 중…"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    is TelegramClient.AuthState.LoggedOut -> {
                        Text(
                            "텔레그램에서 로그아웃되어 있습니다",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Button(
                            onClick = { vm.openTelegram() },
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                        ) { Text("로그인 시작") }
                    }
                    is TelegramClient.AuthState.WaitPhoneNumber -> {
                        PhoneStep(vm)
                    }
                    is TelegramClient.AuthState.WaitCode -> {
                        CodeStep(vm, state.phoneNumber)
                    }
                    is TelegramClient.AuthState.WaitPassword -> {
                        PasswordStep(vm, state.hint)
                    }
                    is TelegramClient.AuthState.WaitOtherDevice -> {
                        Text(
                            "다른 기기에서 승인 대기 중",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "아래 링크를 텔레그램이 로그인된 다른 기기에서 열면 " +
                                "이 앱의 로그인이 승인됩니다.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(state.link)),
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                        ) { Text("텔레그램 앱에서 열기") }
                        TextButton(onClick = {
                            // Fallback when no Telegram app answers the
                            // deep link: hand the link over manually.
                            runCatching {
                                context.getSystemService(ClipboardManager::class.java)
                                    ?.setPrimaryClip(
                                        ClipData.newPlainText("telegram login", state.link),
                                    )
                                Toast.makeText(context, "링크를 복사했어요", Toast.LENGTH_SHORT).show()
                            }
                        }) { Text("링크 복사") }
                        RestartAuthButton(vm)
                    }
                    is TelegramClient.AuthState.WaitRegistration -> {
                        Text(
                            "새 번호 가입은 이 앱에서 지원하지 않아요",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "이미 텔레그램을 쓰고 있는 번호로 로그인해 주세요.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        RestartAuthButton(vm)
                    }
                    is TelegramClient.AuthState.Ready -> {
                        Text(
                            "텔레그램에 로그인되어 있습니다",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (state.displayName.isNotEmpty()) {
                            Text(
                                state.displayName,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                        Text(
                            "텔레그램 메시지 링크(t.me/…)를 붙여넣으면 그 메시지의 " +
                                "동영상이나 파일을 받아요. 비공개 채널도 로그인한 계정이 " +
                                "볼 수 있으면 받을 수 있습니다.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = onBack,
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                        ) { Text("닫기") }
                        OutlinedButton(
                            onClick = { vm.tgLogout() },
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                        ) { Text("로그아웃") }
                    }
                    is TelegramClient.AuthState.NotConfigured -> {
                        // The key form above is already showing.
                        Text(
                            "먼저 앱 키를 저장해 주세요",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                if (auth !is TelegramClient.AuthState.Ready) {
                    TextButton(onClick = { editingKeys = true }) {
                        Text("앱 키 변경")
                    }
                }
            }
            // One-shot errors: a failed submit (vm.tgError) or an
            // async TDLib notice (dropped session, bad keys).
            val errorText = vm.tgError ?: notice
            if (errorText != null) {
                Text(
                    errorText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(24.dp))
            TextButton(onClick = onShowLicenses) {
                Text("오픈소스 라이선스")
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ApiKeyForm(vm: MainViewModel, canCancel: Boolean, onDone: () -> Unit) {
    val context = LocalContext.current
    val existing = remember { TelegramPrefs.apiKeys(context) }
    var apiId by rememberSaveable { mutableStateOf(existing?.apiId?.toString() ?: "") }
    var apiHash by rememberSaveable { mutableStateOf(existing?.apiHash ?: "") }
    Text("텔레그램 앱 키", style = MaterialTheme.typography.titleMedium)
    Text(
        "텔레그램 다운로드에는 이 앱 전용 키가 한 번 필요합니다.\n" +
            "① 텔레그램 앱에서 쓰는 번호로 my.telegram.org에 로그인\n" +
            "② 'API development tools'에서 앱을 등록하면 api_id와 api_hash가 발급됩니다\n" +
            "③ 발급된 값을 아래에 붙여넣어 주세요. 키는 이 기기에만 저장됩니다.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val focusManager = LocalFocusManager.current
    val finish = onDone
    OutlinedTextField(
        value = apiId,
        onValueChange = { apiId = it.filter { ch -> ch.isDigit() } },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("api_id") },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Next,
        ),
        keyboardActions = KeyboardActions(
            onNext = { focusManager.moveFocus(FocusDirection.Down) },
        ),
        singleLine = true,
    )
    OutlinedTextField(
        value = apiHash,
        onValueChange = { apiHash = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("api_hash") },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = {
            if (apiId.isNotBlank() && apiHash.isNotBlank()) {
                vm.tgSaveKeys(apiId, apiHash)
                finish()
            }
        }),
        singleLine = true,
    )
    Button(
        onClick = {
            vm.tgSaveKeys(apiId, apiHash)
            onDone()
        },
        modifier = Modifier.fillMaxWidth().height(52.dp),
        enabled = apiId.isNotBlank() && apiHash.isNotBlank(),
    ) { Text("저장하고 로그인 시작") }
    if (canCancel) {
        TextButton(onClick = onDone) { Text("취소") }
    }
}

@Composable
private fun PhoneStep(vm: MainViewModel) {
    var phone by rememberSaveable { mutableStateOf("") }
    Text("전화번호 입력", style = MaterialTheme.typography.titleMedium)
    Text(
        "텔레그램 계정의 전화번호를 국가번호부터 입력해 주세요. " +
            "예: 한국 번호는 +821012345678",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = phone,
        onValueChange = { phone = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("전화번호") },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Phone,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = {
            if (phone.isNotBlank() && !vm.tgBusy) vm.tgSubmitPhone(phone)
        }),
        enabled = !vm.tgBusy,
        singleLine = true,
    )
    Button(
        onClick = { vm.tgSubmitPhone(phone) },
        modifier = Modifier.fillMaxWidth().height(52.dp),
        enabled = phone.isNotBlank() && !vm.tgBusy,
    ) { Text(if (vm.tgBusy) "보내는 중…" else "인증코드 받기") }
}

@Composable
private fun RestartAuthButton(vm: MainViewModel) {
    TextButton(
        onClick = { vm.restartTelegramAuth() },
        enabled = !vm.tgBusy,
    ) { Text("전화번호 다시 입력") }
}

@Composable
private fun CodeStep(vm: MainViewModel, phoneNumber: String) {
    var code by rememberSaveable { mutableStateOf("") }
    Text("인증코드 입력", style = MaterialTheme.typography.titleMedium)
    Text(
        (if (phoneNumber.isNotEmpty()) "$phoneNumber 로 " else "") +
            "텔레그램 앱(또는 문자)에 도착한 인증코드를 입력해 주세요.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = code,
        onValueChange = { code = it.filter { ch -> ch.isDigit() } },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("인증코드") },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = {
            if (code.isNotBlank() && !vm.tgBusy) vm.tgSubmitCode(code)
        }),
        enabled = !vm.tgBusy,
        singleLine = true,
    )
    Button(
        onClick = { vm.tgSubmitCode(code) },
        modifier = Modifier.fillMaxWidth().height(52.dp),
        enabled = code.isNotBlank() && !vm.tgBusy,
    ) { Text(if (vm.tgBusy) "확인 중…" else "확인") }
    Spacer(Modifier.height(8.dp))
    RestartAuthButton(vm)
}

@Composable
private fun PasswordStep(vm: MainViewModel, hint: String) {
    var password by rememberSaveable { mutableStateOf("") }
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    Text("2단계 인증 비밀번호", style = MaterialTheme.typography.titleMedium)
    if (hint.isNotEmpty()) {
        Text(
            "힌트: $hint",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("비밀번호") },
        visualTransformation = if (passwordVisible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        trailingIcon = {
            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                Icon(
                    if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = if (passwordVisible) "비밀번호 숨기기" else "비밀번호 보기",
                )
            }
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = {
            if (password.isNotEmpty() && !vm.tgBusy) vm.tgSubmitPassword(password)
        }),
        enabled = !vm.tgBusy,
        singleLine = true,
    )
    Button(
        onClick = { vm.tgSubmitPassword(password) },
        modifier = Modifier.fillMaxWidth().height(52.dp),
        enabled = password.isNotEmpty() && !vm.tgBusy,
    ) { Text(if (vm.tgBusy) "확인 중…" else "확인") }
    Spacer(Modifier.height(8.dp))
    RestartAuthButton(vm)
}
