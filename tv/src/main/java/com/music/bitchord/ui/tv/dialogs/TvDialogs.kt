package com.music.bitchord.ui.tv.dialogs

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Laptop
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.ManageAccounts
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.music.bitchord.BuildConfig
import com.music.bitchord.auth.GoogleAccountSession
import com.music.bitchord.auth.WebSessionMode
import com.music.bitchord.auth.YouTubeProfile
import com.music.bitchord.connect.LanConnect
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvPinThrottle
import com.music.bitchord.data.settings.TvSettings
import kotlin.math.ceil
import kotlinx.coroutines.delay
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.configureTvSignInWebView
import com.music.bitchord.ui.onSignedIn
import com.music.bitchord.ui.tv.TvAppMark
import com.music.bitchord.ui.tv.auth.TvAuthServer
import com.music.bitchord.ui.tv.auth.TvQrCodeView
import com.music.bitchord.ui.tv.components.TvActivityIndicator
import com.music.bitchord.ui.tv.components.TvArtwork
import com.music.bitchord.ui.tv.components.TvButton
import com.music.bitchord.ui.tv.components.TvDialog
import com.music.bitchord.ui.tv.components.TvDialogButton
import com.music.bitchord.ui.tv.components.TvListHeader
import com.music.bitchord.ui.tv.components.TvListRow
import com.music.bitchord.ui.tv.components.TvTextField
import com.music.bitchord.ui.tv.components.tvClick
import com.music.bitchord.ui.tv.components.tvInitialFocus
import com.music.bitchord.ui.tv.components.tvLift
import com.music.bitchord.ui.tv.components.tvPlatter
import com.music.bitchord.ui.tv.display.TvRefreshRateController
import com.music.bitchord.ui.tv.display.TvRefreshRatePreference
import com.music.bitchord.ui.tv.personalization.AppThemeOption
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private enum class AccountDialogMode { Profiles, SignInChoose, SignInPhone, SignInTv }

/** Account: profile switcher, who is signed in, or ways to sign in from a TV. */
@Composable
fun TvAccountDialog(
    viewModel: MainViewModel,
    onDismiss: () -> Unit,
    onSignOut: () -> Unit = {},
    /** Offer signing in with a phone (QR). Off goes straight to signing in on the TV. */
    allowPhoneSignIn: Boolean = false,
) {
    val googleAccounts by viewModel.googleAccounts.collectAsStateWithLifecycle()
    val activeAccountId by viewModel.activeAccountId.collectAsStateWithLifecycle()
    val activeProfileId by viewModel.activeProfileId.collectAsStateWithLifecycle()
    val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()

    var mode by remember {
        mutableStateOf(
            if (googleAccounts.isNotEmpty() || signedIn) {
                AccountDialogMode.Profiles
            } else if (allowPhoneSignIn) {
                AccountDialogMode.SignInChoose
            } else {
                AccountDialogMode.SignInTv
            }
        )
    }

    val backFromSignIn: () -> Unit = {
        if (googleAccounts.isNotEmpty() || signedIn) {
            mode = AccountDialogMode.Profiles
        } else if (allowPhoneSignIn) {
            mode = AccountDialogMode.SignInChoose
        } else {
            onDismiss()
        }
    }

    when (mode) {
        AccountDialogMode.Profiles -> {
            TvProfileSwitcher(
                googleAccounts = googleAccounts,
                activeAccountId = activeAccountId,
                activeProfileId = activeProfileId,
                onSelectProfile = { account, profile ->
                    viewModel.selectProfile(account.accountId, profile.profileId, profile)
                    onDismiss()
                },
                onRemoveAccount = { account ->
                    TvSettings.wipeAllPins()
                    viewModel.removeAccount(account.accountId)
                    onSignOut()
                    onDismiss()
                },
                onDismiss = onDismiss,
            )
        }
        AccountDialogMode.SignInChoose -> TvDialog(
            title = "Sign In to YouTube Music",
            message = "Your library, playlists and recommendations follow your account.",
            onDismissRequest = backFromSignIn,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                TvListRow(
                    title = "Sign In on This TV",
                    subtitle = "Use the remote to sign in to Google.",
                    leadingIcon = Icons.Rounded.Tv,
                    modifier = Modifier.tvInitialFocus(),
                    onClick = { mode = AccountDialogMode.SignInTv },
                )
                TvListRow(
                    title = "Sign In with Your Phone",
                    subtitle = "Scan a code with a phone on the same Wi-Fi.",
                    leadingIcon = Icons.Rounded.PhoneAndroid,
                    onClick = { mode = AccountDialogMode.SignInPhone },
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            TvDialogButton(
                text = if (googleAccounts.isNotEmpty() || signedIn) "Back" else "Not Now",
                onClick = backFromSignIn,
            )
        }
        AccountDialogMode.SignInPhone -> TvPhoneSignIn(viewModel = viewModel, onBack = backFromSignIn)
        AccountDialogMode.SignInTv -> TvGoogleSignIn(
            viewModel = viewModel,
            onBack = backFromSignIn,
            onSignedIn = onDismiss,
        )
    }
}

/** Full-screen Apple-style profile switcher for Android TV. */
@Composable
private fun TvProfileSwitcher(
    googleAccounts: List<GoogleAccountSession>,
    activeAccountId: String?,
    activeProfileId: String?,
    onSelectProfile: (GoogleAccountSession, YouTubeProfile) -> Unit,
    onRemoveAccount: (GoogleAccountSession) -> Unit,
    onDismiss: () -> Unit,
) {
    var pendingUnlockProfile by remember { mutableStateOf<Pair<GoogleAccountSession, YouTubeProfile>?>(null) }
    var pendingUnlockSettingsProfile by remember { mutableStateOf<Pair<GoogleAccountSession, YouTubeProfile>?>(null) }
    var selectedAccountForSettings by remember { mutableStateOf<Pair<GoogleAccountSession, YouTubeProfile>?>(null) }
    var unlockError by remember { mutableStateOf<String?>(null) }
    var unlockSettingsError by remember { mutableStateOf<String?>(null) }

    val allProfiles = remember(googleAccounts) {
        googleAccounts.flatMap { account ->
            if (account.profiles.isNotEmpty()) {
                val personal = account.profiles.filterNot { it.isBrandAccount }
                val brand = account.profiles.filter { it.isBrandAccount }
                (personal + brand).map { profile -> account to profile }
            } else {
                listOf(
                    account to YouTubeProfile(
                        profileId = "default:${account.accountId}",
                        name = account.name.ifBlank { "Personal" },
                        handle = account.email,
                    )
                )
            }
        }
    }

    val currentSelectedProfile = remember(allProfiles, activeAccountId, activeProfileId) {
        if (activeProfileId != null) {
            allProfiles.firstOrNull { it.second.profileId == activeProfileId }?.second
        } else if (activeAccountId != null) {
            allProfiles.firstOrNull { it.first.accountId == activeAccountId }?.second
        } else {
            allProfiles.firstOrNull()?.second
        }
    }
    val isCurrentProfileLocked = currentSelectedProfile?.let { TvSettings.isProfileLocked(it.profileId) } == true
    val context = LocalContext.current

    val settingsPair = selectedAccountForSettings
    if (settingsPair != null) {
        TvAccountSettingsDialog(
            account = settingsPair.first,
            profile = settingsPair.second,
            onSignOut = {
                onRemoveAccount(settingsPair.first)
                selectedAccountForSettings = null
            },
            onDismiss = { selectedAccountForSettings = null },
        )
    }

    val unlockPair = pendingUnlockProfile
    if (unlockPair != null) {
        TvPinDialog(
            title = "Enter 4-Digit PIN",
            message = "Profile is locked. Enter PIN for ${unlockPair.second.name}",
            errorMessage = unlockError,
            throttleKey = unlockPair.second.profileId,
            onPinEntered = { entered ->
                val correct = TvSettings.verifyProfilePinAsync(unlockPair.second.profileId, entered)
                if (correct) {
                    unlockError = null
                    val (account, profile) = unlockPair
                    pendingUnlockProfile = null
                    onSelectProfile(account, profile)
                } else {
                    unlockError = "Incorrect PIN. Try again."
                }
                correct
            },
            onDismiss = {
                pendingUnlockProfile = null
                unlockError = null
            },
        )
    }

    val unlockSettingsPair = pendingUnlockSettingsProfile
    if (unlockSettingsPair != null) {
        TvPinDialog(
            title = "Enter 4-Digit PIN",
            message = "Profile is locked. Enter PIN for ${unlockSettingsPair.second.name}",
            errorMessage = unlockSettingsError,
            throttleKey = unlockSettingsPair.second.profileId,
            onPinEntered = { entered ->
                val correct = TvSettings.verifyProfilePinAsync(unlockSettingsPair.second.profileId, entered)
                if (correct) {
                    unlockSettingsError = null
                    val (account, profile) = unlockSettingsPair
                    pendingUnlockSettingsProfile = null
                    selectedAccountForSettings = account to profile
                } else {
                    unlockSettingsError = "Incorrect PIN. Try again."
                }
                correct
            },
            onDismiss = {
                pendingUnlockSettingsProfile = null
                unlockSettingsError = null
            },
        )
    }

    Dialog(
        onDismissRequest = {
            if (!isCurrentProfileLocked) {
                onDismiss()
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = !isCurrentProfileLocked,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BackHandler {
            if (isCurrentProfileLocked) {
                context.findActivity()?.finish()
            } else {
                onDismiss()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF2111113)),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = 36.dp, horizontal = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                TvAppMark(size = 64.dp)

                Spacer(modifier = Modifier.height(18.dp))

                Text(
                    text = if (allProfiles.isEmpty()) "Sign In" else "Who's watching?",
                    style = TvType.Title.copy(fontSize = 32.sp, fontWeight = FontWeight.Bold),
                    color = TvGlass.TextPrimary,
                    textAlign = TextAlign.Center,
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = if (allProfiles.isEmpty()) {
                        "Nobody is signed in. Add a YouTube Music account to access your music."
                    } else {
                        "Choose a profile to switch your library, playlists and recommendations."
                    },
                    style = TvType.Callout,
                    color = TvGlass.TextSecondary,
                    textAlign = TextAlign.Center,
                )

                Spacer(modifier = Modifier.height(32.dp))

                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
                    modifier = Modifier.focusGroup(),
                ) {
                    itemsIndexed(
                        items = allProfiles,
                        key = { _, pair -> "${pair.first.accountId}:${pair.second.profileId}" },
                        contentType = { _, _ -> "profile" },
                    ) { index, (account, profile) ->
                        var itemFocused by remember { mutableStateOf(false) }

                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.onFocusChanged { itemFocused = it.hasFocus },
                        ) {
                            TvProfileCard(
                                account = account,
                                profile = profile,
                                modifier = Modifier
                                    .tvInitialFocus(enabled = index == 0)
                                    .focusProperties {
                                        if (index == 0) left = FocusRequester.Cancel
                                        if (index == allProfiles.lastIndex) right = FocusRequester.Cancel
                                    },
                                onClick = {
                                    if (TvSettings.isProfileLocked(profile.profileId)) {
                                        unlockError = null
                                        pendingUnlockProfile = account to profile
                                    } else {
                                        onSelectProfile(account, profile)
                                    }
                                },
                            )

                            TvProfileSettingsButton(
                                visible = itemFocused,
                                modifier = Modifier.focusProperties {
                                    if (index == 0) left = FocusRequester.Cancel
                                    if (index == allProfiles.lastIndex) right = FocusRequester.Cancel
                                },
                                onClick = {
                                    if (TvSettings.isProfileLocked(profile.profileId)) {
                                        unlockSettingsError = null
                                        pendingUnlockSettingsProfile = account to profile
                                    } else {
                                        selectedAccountForSettings = account to profile
                                    }
                                },
                            )
                        }
                    }
                }

                if (!isCurrentProfileLocked) {
                    Spacer(modifier = Modifier.height(28.dp))

                    TvButton(
                        text = "Cancel",
                        onClick = onDismiss,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvProfileCard(
    account: GoogleAccountSession,
    profile: YouTubeProfile,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(20.dp)

    Column(
        modifier = modifier
            .width(170.dp)
            .height(210.dp)
            .tvLift(interaction, shape, focusedScale = 1.08f, elevation = 20.dp)
            .tvPlatter(
                interaction,
                resting = TvGlass.Fill,
                focused = TvGlass.Platter,
            )
            .tvClick(interaction, onClick = onClick)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(88.dp)
                .clip(CircleShape)
                .background(TvGlass.Placeholder),
            contentAlignment = Alignment.Center,
        ) {
            if (!profile.avatar.isNullOrBlank()) {
                TvArtwork(
                    url = profile.avatar,
                    px = 256,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.Person,
                    contentDescription = null,
                    tint = if (focused) TvGlass.OnPlatterSecondary else TvGlass.TextSecondary,
                    modifier = Modifier.size(44.dp),
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Text(
            text = profile.name.ifBlank { account.name.ifBlank { "Account" } },
            style = TvType.CardTitle.copy(fontWeight = FontWeight.Bold),
            color = if (focused) TvGlass.OnPlatter else TvGlass.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(4.dp))

        val handleOrEmail = profile.handle.ifBlank {
            account.email.ifBlank {
                if (profile.isBrandAccount) "Brand account" else ""
            }
        }
        if (handleOrEmail.isNotBlank()) {
            Text(
                text = handleOrEmail,
                style = TvType.Caption,
                color = if (focused) TvGlass.OnPlatterSecondary else TvGlass.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun TvProfileSettingsButton(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()

    val alpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(180),
        label = "settingsButtonAlpha",
    )

    Box(
        modifier = modifier
            .size(38.dp)
            .graphicsLayer { this.alpha = alpha }
            .focusProperties { canFocus = visible }
            .tvLift(interaction, CircleShape, focusedScale = 1.15f, elevation = 8.dp)
            .tvPlatter(interaction, resting = Color.Transparent, focused = TvGlass.Platter)
            .tvClick(interaction, enabled = visible, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.Settings,
            contentDescription = "Account Settings",
            tint = if (focused) TvGlass.OnPlatter else TvGlass.TextPrimary,
            modifier = Modifier.size(18.dp),
        )
    }
}

private enum class PinMode { Set, Confirm, Remove, SignOut }

@Composable
private fun TvAccountSettingsDialog(
    account: GoogleAccountSession,
    profile: YouTubeProfile,
    onSignOut: () -> Unit,
    onDismiss: () -> Unit,
) {
    var isLocked by remember { mutableStateOf(TvSettings.isProfileLocked(profile.profileId)) }
    var pinMode by remember { mutableStateOf<PinMode?>(null) }
    var tempPin by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }

    when (pinMode) {
        PinMode.Set -> {
            TvPinDialog(
                title = "Set 4-Digit PIN",
                message = "Create a 4-digit PIN for ${profile.name}",
                errorMessage = pinError,
                onPinEntered = { entered ->
                    tempPin = entered
                    pinError = null
                    pinMode = PinMode.Confirm
                    true
                },
                onDismiss = { pinMode = null; pinError = null },
            )
        }
        PinMode.Confirm -> {
            TvPinDialog(
                title = "Confirm 4-Digit PIN",
                message = "Re-enter your 4-digit PIN",
                errorMessage = pinError,
                onPinEntered = { entered ->
                    if (entered == tempPin) {
                        TvSettings.setProfilePinAsync(profile.profileId, entered)
                        isLocked = true
                        pinMode = null
                        pinError = null
                        true
                    } else {
                        pinError = "PINs did not match. Try again."
                        pinMode = PinMode.Set
                        false
                    }
                },
                onDismiss = { pinMode = null; pinError = null },
            )
        }
        PinMode.Remove -> {
            TvPinDialog(
                title = "Turn Off App Lock",
                message = "Enter current 4-digit PIN to remove lock",
                errorMessage = pinError,
                throttleKey = profile.profileId,
                onPinEntered = { entered ->
                    val correct = TvSettings.verifyProfilePinAsync(profile.profileId, entered)
                    if (correct) {
                        TvSettings.setProfilePinAsync(profile.profileId, null)
                        isLocked = false
                        pinMode = null
                        pinError = null
                    } else {
                        pinError = "Incorrect PIN"
                    }
                    correct
                },
                onDismiss = { pinMode = null; pinError = null },
            )
        }
        PinMode.SignOut -> {
            TvPinDialog(
                title = "Sign Out",
                message = "Enter 4-digit PIN to sign out ${profile.name}",
                errorMessage = pinError,
                throttleKey = profile.profileId,
                onPinEntered = { entered ->
                    val correct = TvSettings.verifyProfilePinAsync(profile.profileId, entered)
                    if (correct) {
                        TvSettings.wipeAllPins()
                        pinMode = null
                        pinError = null
                        onSignOut()
                        onDismiss()
                    } else {
                        pinError = "Incorrect PIN"
                    }
                    correct
                },
                onDismiss = { pinMode = null; pinError = null },
            )
        }
        null -> {
            val isFirstProfile = !profile.isBrandAccount ||
                account.profiles.firstOrNull { !it.isBrandAccount }?.profileId == profile.profileId ||
                account.profiles.firstOrNull()?.profileId == profile.profileId ||
                account.profiles.isEmpty()

            TvDialog(
                title = profile.name.ifBlank { account.name.ifBlank { "Account Settings" } },
                message = profile.handle.ifBlank { account.email.ifBlank { null } },
                onDismissRequest = onDismiss,
            ) {
                TvArtwork(
                    url = profile.avatar ?: account.profiles.firstOrNull()?.avatar,
                    px = 240,
                    shape = CircleShape,
                    modifier = Modifier
                        .padding(bottom = 21.dp)
                        .size(77.dp),
                )

                Column(
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    TvListRow(
                        title = "App Lock (4-Digit PIN)",
                        subtitle = if (isLocked) "Profile lock is On" else "Profile lock is Off",
                        value = if (isLocked) "On" else "Off",
                        leadingIcon = if (isLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                        onClick = {
                            pinError = null
                            pinMode = if (isLocked) PinMode.Remove else PinMode.Set
                        },
                    )

                    if (isFirstProfile) {
                        TvListRow(
                            title = "Sign Out",
                            subtitle = "Remove this account from TV",
                            destructive = true,
                            leadingIcon = Icons.AutoMirrored.Rounded.Logout,
                            onClick = {
                                if (isLocked) {
                                    pinError = null
                                    pinMode = PinMode.SignOut
                                } else {
                                    TvSettings.wipeAllPins()
                                    onSignOut()
                                    onDismiss()
                                }
                            },
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                TvDialogButton(text = "Done", onClick = onDismiss, initialFocus = true)
            }
        }
    }
}

@Composable
private fun TvPinDialog(
    title: String,
    message: String,
    errorMessage: String? = null,
    throttleKey: String? = null,
    onPinEntered: suspend (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf(errorMessage) }
    var throttleText by remember { mutableStateOf<String?>(null) }
    var cooldownTrigger by remember { mutableLongStateOf(0L) }
    var isInputBlocked by remember { mutableStateOf(false) }
    var verifying by remember { mutableStateOf(false) }
    val lockedOut = isInputBlocked || verifying

    val cancelFocusRequester = remember { FocusRequester() }
    val firstKeyFocusRequester = remember { FocusRequester() }

    val keypadAlpha by animateFloatAsState(
        targetValue = if (lockedOut) 0.35f else 1f,
        animationSpec = tween(250),
        label = "keypadAlpha",
    )

    LaunchedEffect(isInputBlocked) {
        if (isInputBlocked) {
            runCatching { cancelFocusRequester.requestFocus() }
        } else {
            runCatching { firstKeyFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(errorMessage) {
        if (!errorMessage.isNullOrBlank()) {
            localError = errorMessage
        }
    }

    LaunchedEffect(throttleKey, cooldownTrigger) {
        val remainingMs = throttleKey?.let { TvPinThrottle.getDelayRemainingMs(it) } ?: 0L

        if (remainingMs > 0L) {
            isInputBlocked = true
            val sec = ceil(remainingMs / 1000.0).toInt()
            val timeStr = TvPinThrottle.formatDuration(sec)
            throttleText = "Try again in $timeStr"
            delay(remainingMs)
            isInputBlocked = false
            throttleText = null
            localError = null
        } else {
            isInputBlocked = false
            throttleText = null
        }
    }

    val submitPin: (String) -> Unit = { candidate ->
        if (!isInputBlocked && !verifying && candidate.length == 4) {
            verifying = true
            scope.launch {
                try {
                    val success = onPinEntered(candidate)
                    if (!success) {
                        pin = ""
                        val delayMs = throttleKey?.let { TvPinThrottle.recordFailure(it) } ?: 0L
                        localError = errorMessage ?: "Incorrect PIN"
                        if (delayMs > 0L) {
                            val sec = ceil(delayMs / 1000.0).toInt()
                            val timeStr = TvPinThrottle.formatDuration(sec)
                            throttleText = "Try again in $timeStr"
                            isInputBlocked = true
                            cooldownTrigger = System.currentTimeMillis()
                        } else {
                            throttleText = null
                            isInputBlocked = false
                        }
                    } else {
                        throttleKey?.let { TvPinThrottle.recordSuccess(it) }
                    }
                } finally {
                    verifying = false
                }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BackHandler { onDismiss() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF2111113))
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false

                    val digit = when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> '0'
                        KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> '1'
                        KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> '2'
                        KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> '3'
                        KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> '4'
                        KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> '5'
                        KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> '6'
                        KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> '7'
                        KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> '8'
                        KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> '9'
                        else -> null
                    }
                    if (digit != null) {
                        if (isInputBlocked) return@onPreviewKeyEvent true
                        if (pin.length < 4) {
                            localError = null
                            val next = pin + digit
                            pin = next
                            if (next.length == 4) {
                                submitPin(next)
                            }
                            return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent true
                    } else if (event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DEL) {
                        if (isInputBlocked) return@onPreviewKeyEvent true
                        if (pin.isNotEmpty()) {
                            pin = pin.dropLast(1)
                            localError = null
                            return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent false
                    }
                    false
                },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .width(420.dp)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = title,
                    style = TvType.Title.copy(fontSize = 24.sp, fontWeight = FontWeight.Bold),
                    color = TvGlass.TextPrimary,
                    textAlign = TextAlign.Center,
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = message,
                    style = TvType.Callout,
                    color = TvGlass.TextSecondary,
                    textAlign = TextAlign.Center,
                )

                Spacer(modifier = Modifier.height(24.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    repeat(4) { index ->
                        val filled = index < pin.length
                        Box(
                            modifier = Modifier
                                .size(width = 54.dp, height = 62.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (filled) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f)
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (filled) "●" else "",
                                style = TvType.Title.copy(fontSize = 22.sp),
                                color = TvGlass.TextPrimary,
                            )
                        }
                    }
                }

                val displayError = when {
                    throttleText != null -> {
                        val base = localError
                            ?.removeSuffix(".")
                            ?.replace(Regex("\\.?\\s*Try again\\.?$", RegexOption.IGNORE_CASE), "")
                            ?.trim()
                        if (!base.isNullOrBlank()) "$base. $throttleText" else throttleText
                    }
                    !localError.isNullOrBlank() -> localError
                    else -> null
                }

                if (!displayError.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = displayError,
                        style = TvType.Caption.copy(fontWeight = FontWeight.SemiBold),
                        color = TvGlass.Destructive,
                        textAlign = TextAlign.Center,
                    )
                }

                Spacer(modifier = Modifier.height(28.dp))

                val keys = listOf(
                    listOf("1", "2", "3"),
                    listOf("4", "5", "6"),
                    listOf("7", "8", "9"),
                    listOf("C", "0", "⌫"),
                )

                Column(
                    modifier = Modifier.graphicsLayer { alpha = keypadAlpha },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    keys.forEachIndexed { rowIndex, row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { label ->
                                val interaction = remember { MutableInteractionSource() }
                                val focused by interaction.collectIsFocusedAsState()

                                Box(
                                    modifier = Modifier
                                        .size(width = 68.dp, height = 44.dp)
                                        .tvLift(
                                            interaction,
                                            RoundedCornerShape(10.dp),
                                            focusedScale = if (isInputBlocked) 1f else 1.1f,
                                            elevation = if (isInputBlocked) 0.dp else 8.dp,
                                        )
                                        .tvPlatter(
                                            interaction,
                                            resting = TvGlass.Fill,
                                            focused = if (isInputBlocked) TvGlass.Fill else TvGlass.Platter,
                                        )
                                        .tvClick(interaction, enabled = !isInputBlocked) {
                                            if (isInputBlocked) return@tvClick
                                            when (label) {
                                                "C" -> {
                                                    pin = ""
                                                    localError = null
                                                }
                                                "⌫" -> {
                                                    if (pin.isNotEmpty()) {
                                                        pin = pin.dropLast(1)
                                                        localError = null
                                                    }
                                                }
                                                else -> {
                                                    if (pin.length < 4) {
                                                        localError = null
                                                        val next = pin + label
                                                        pin = next
                                                        if (next.length == 4) {
                                                            submitPin(next)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        .then(
                                            if (rowIndex == 0 && label == "1") {
                                                Modifier
                                                    .focusRequester(firstKeyFocusRequester)
                                                    .tvInitialFocus()
                                            } else Modifier
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = label,
                                        style = TvType.Body.copy(fontWeight = FontWeight.Bold, fontSize = 16.sp),
                                        color = if (isInputBlocked) TvGlass.TextSecondary.copy(alpha = 0.5f)
                                                else if (focused) TvGlass.OnPlatter else TvGlass.TextPrimary,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                TvButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    modifier = Modifier.focusRequester(cancelFocusRequester),
                )
            }
        }
    }
}






/** A code for the phone to open; the TV serves a page there that takes the session. */
@Composable
private fun TvPhoneSignIn(viewModel: MainViewModel, onBack: () -> Unit) {
    var url by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) {
        scope.launch {
            TvAuthServer.start { cookie ->
                scope.launch(Dispatchers.Main) { viewModel.onSignedIn(cookie) }
            }?.let { (port, ip) -> url = "http://$ip:$port/" }
        }
        onDispose { TvAuthServer.stop() }
    }

    TvDialog(title = "Sign In with Your Phone", width = 576.dp, onDismissRequest = onBack) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(29.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(160.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(Color.White),
                contentAlignment = Alignment.Center,
            ) {
                val link = url
                if (link != null) TvQrCodeView(content = link, size = 147.dp) else TvActivityIndicator(color = Color.Black)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                TvStep(1, "Connect your phone to the same Wi-Fi as this TV.")
                TvStep(2, "Scan the code, or open ${url ?: "the address shown here"}.")
                TvStep(3, "Follow the steps on your phone. This TV signs in by itself.")
            }
        }
        Spacer(modifier = Modifier.height(24.dp))
        TvDialogButton(text = "Back", onClick = onBack, initialFocus = true, modifier = Modifier.width(256.dp))
    }
}

@Composable
private fun TvStep(number: Int, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(11.dp), verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .size(21.dp)
                .clip(CircleShape)
                .background(TvGlass.Fill),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = number.toString(), style = TvType.Caption, color = TvGlass.TextPrimary)
        }
        Text(text = text, style = TvType.Callout, color = TvGlass.TextSecondary, modifier = Modifier.weight(1f))
    }
}

/** Google's own sign-in page, full screen, with the finish and cancel controls above it. */
@Composable
private fun TvGoogleSignIn(viewModel: MainViewModel, onBack: () -> Unit, onSignedIn: () -> Unit) {
    var capture by remember { mutableIntStateOf(0) }
    // Google's page owns the D-pad while one of its fields has focus, so Up can't
    // be counted on to reach the buttons above it. Back does: the first press
    // comes up to Done / Cancel, a second leaves sign-in.
    val doneFocus = remember { FocusRequester() }
    var headerHasFocus by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = {
            if (headerHasFocus) onBack() else runCatching { doneFocus.requestFocus() }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF141416)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp, vertical = 14.dp)
                    .onFocusChanged { headerHasFocus = it.hasFocus },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Sign In to YouTube Music",
                        style = TvType.Headline,
                        color = TvGlass.TextPrimary,
                    )
                    Text(
                        text = "Press Back for Done or Cancel",
                        style = TvType.Caption,
                        color = TvGlass.TextTertiary,
                    )
                }
                TvButton(text = "Cancel", onClick = onBack)
                Spacer(modifier = Modifier.width(10.dp))
                TvButton(text = "Done", isPrimary = true, onClick = { capture++ }, modifier = Modifier.focusRequester(doneFocus))
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                com.music.bitchord.auth.YtMusicLoginScreen(
                    mode = WebSessionMode.SIGN_IN,
                    configureWebView = ::configureTvSignInWebView,
                    captureRequest = capture,
                    onPageReady = { ready -> if (ready) capture++ },
                    onCaptured = { session ->
                        viewModel.onWebSession(session, WebSessionMode.SIGN_IN) { success ->
                            if (success) onSignedIn()
                        }
                    },
                )
            }
        }
    }
}

@Composable
fun TvDiscordDialog(onDismiss: () -> Unit) {
    val enabled by AppSettings.discordRpcEnabled.collectAsStateWithLifecycle()
    val savedToken by AppSettings.discordToken.collectAsStateWithLifecycle()
    var token by remember { mutableStateOf(savedToken) }

    TvDialog(
        title = "Discord",
        message = "Show what you're listening to in your Discord status.",
        onDismissRequest = onDismiss,
    ) {
        TvTextField(
            value = token,
            onValueChange = { token = it },
            placeholder = "Discord Token",
            modifier = Modifier.tvInitialFocus(),
        )
        Spacer(modifier = Modifier.height(16.dp))
        TvDialogButton(
            text = if (enabled) "Turn Off" else "Turn On",
            enabled = enabled || token.isNotBlank(),
            onClick = {
                AppSettings.setDiscordToken(token)
                AppSettings.setDiscordRpcEnabled(!enabled)
                onDismiss()
            },
        )
        Spacer(modifier = Modifier.height(6.dp))
        TvDialogButton(text = "Cancel", onClick = onDismiss)
    }
}

@Composable
fun TvScrobbleDialog(onDismiss: () -> Unit) {
    val lastfmEnabled by AppSettings.lastfmEnabled.collectAsStateWithLifecycle()
    val lastfmUser by AppSettings.lastfmUsername.collectAsStateWithLifecycle()
    val listenBrainzEnabled by AppSettings.listenBrainzEnabled.collectAsStateWithLifecycle()
    val listenBrainzToken by AppSettings.listenBrainzToken.collectAsStateWithLifecycle()

    TvDialog(
        title = "Scrobbling",
        message = "Connect these on the BitChord phone app; the TV uses the same accounts.",
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            TvListRow(
                title = "Last.fm",
                value = if (lastfmEnabled && lastfmUser.isNotBlank()) lastfmUser else "Not Connected",
                enabled = false,
                onClick = {},
            )
            TvListRow(
                title = "ListenBrainz",
                value = if (listenBrainzEnabled && listenBrainzToken.isNotBlank()) "Connected" else "Not Connected",
                enabled = false,
                onClick = {},
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        TvDialogButton(text = "OK", onClick = onDismiss, initialFocus = true)
    }
}

@Composable
fun TvAboutDialog(onDismiss: () -> Unit) {
    TvDialog(title = "BitChord", message = "Version ${BuildConfig.VERSION_NAME}", onDismissRequest = onDismiss) {
        TvAppMark(size = 77.dp, modifier = Modifier.padding(bottom = 21.dp))
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            TvListRow(title = "Kushagra Singh", value = "Creator", enabled = false, onClick = {})
            TvListRow(title = "Nithyanantha", value = "TV App", enabled = false, onClick = {})
        }
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = "Free software under the GNU GPL v3. Not affiliated with YouTube or Google.",
            style = TvType.Caption,
            color = TvGlass.TextTertiary,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(18.dp))
        TvDialogButton(text = "OK", onClick = onDismiss, initialFocus = true)
    }
}

@Composable
fun TvRefreshRateDialog(onDismiss: () -> Unit) {
    val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
    val capabilities by TvRefreshRateController.capabilities.collectAsStateWithLifecycle()
    val current by TvRefreshRateController.preference.collectAsStateWithLifecycle()

    TvDialog(
        title = "Refresh Rate",
        message = "Now ${capabilities.currentPhysicalWidth} × ${capabilities.currentPhysicalHeight} at " +
            String.format(java.util.Locale.US, "%.0f Hz", capabilities.actualRefreshRateHz),
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            TvRefreshRatePreference.entries.forEach { preference ->
                val supported = preference != TvRefreshRatePreference.SMOOTH_60 || capabilities.is60HzSupported
                TvListRow(
                    title = preference.label,
                    subtitle = preference.description,
                    trailingIcon = if (preference == current) Icons.Rounded.Check else null,
                    enabled = supported,
                    modifier = if (preference == current) Modifier.tvInitialFocus() else Modifier,
                    onClick = {
                        activity?.let { TvRefreshRateController.setPreference(it, preference) }
                        onDismiss()
                    },
                )
            }
        }
    }
}

@Composable
fun TvThemeDialog(onDismiss: () -> Unit) {
    val currentId by TvSettings.tvTheme.collectAsStateWithLifecycle()
    val current = AppThemeOption.fromId(currentId)

    TvDialog(title = "Appearance", onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            AppThemeOption.entries.forEach { theme ->
                TvListRow(
                    title = theme.title,
                    subtitle = theme.description,
                    trailingIcon = if (theme == current) Icons.Rounded.Check else null,
                    modifier = if (theme == current) Modifier.tvInitialFocus() else Modifier,
                    onClick = {
                        TvSettings.setTvTheme(theme.id)
                        onDismiss()
                    },
                )
            }
        }
    }
}

/**
 * Which lyric databases the player may ask, and in what order. Select turns a
 * source on or off; Left and Right move the focused one up or down the list,
 * since a remote has no way to drag. The last source left on can't be turned off.
 */
@Composable
fun TvLyricsSourcesDialog(onDismiss: () -> Unit) {
    val selected by AppSettings.lyricsSources.collectAsStateWithLifecycle()
    val savedOrder by AppSettings.lyricsSourceOrder.collectAsStateWithLifecycle()
    val wordFirst by AppSettings.prioritizeSyllableSync.collectAsStateWithLifecycle()
    val order = remember(savedOrder) { LyricsSource.ordered(savedOrder) }

    TvDialog(
        title = "Lyrics Sources",
        message = "Select to turn a source on or off. Press Left or Right to move it up or down; the first is asked first.",
        width = 512.dp,
        onDismissRequest = onDismiss,
    ) {
        LazyColumn(
            modifier = Modifier.heightIn(max = 304.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            itemsIndexed(
                order,
                key = { _, source -> source.name },
                contentType = { _, _ -> "source" },
            ) { index, source ->
                val checked = source in selected
                TvListRow(
                    title = source.label,
                    subtitle = source.detail,
                    value = "${index + 1}",
                    leadingIcon = if (checked) Icons.Rounded.Check else null,
                    modifier = Modifier
                        .tvInitialFocus(enabled = index == 0)
                        .onKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                            val target = when (event.nativeKeyEvent.keyCode) {
                                KeyEvent.KEYCODE_DPAD_LEFT -> index - 1
                                KeyEvent.KEYCODE_DPAD_RIGHT -> index + 1
                                else -> return@onKeyEvent false
                            }
                            if (target in order.indices) {
                                AppSettings.setLyricsSourceOrder(
                                    order.toMutableList().apply { add(target, removeAt(index)) },
                                )
                            }
                            true
                        },
                    onClick = {
                        if (checked && selected.size <= 1) return@TvListRow
                        AppSettings.setLyricsSources(if (checked) selected - source else selected + source)
                    },
                )
            }
            item(key = "wordFirst", contentType = "toggle") {
                TvListRow(
                    title = "Prefer Word-Synced",
                    subtitle = "Hold out for word-by-word lyrics before settling for line-by-line.",
                    value = if (wordFirst) "On" else "Off",
                    onClick = { AppSettings.setPrioritizeSyllableSync(!wordFirst) },
                )
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        TvDialogButton(text = "Reset to Default", onClick = AppSettings::resetLyricsSourceSettings)
        Spacer(modifier = Modifier.height(6.dp))
        TvDialogButton(text = "Done", onClick = onDismiss)
    }
}

private fun formatConnectDeviceLabel(platform: String, form: String): String = when {
    form == "tv" -> "Android TV"
    platform.equals("windows", ignoreCase = true) -> "Windows PC"
    platform.equals("macos", ignoreCase = true) -> if (form == "desktop") "Mac Desktop" else "MacBook"
    platform.equals("linux", ignoreCase = true) -> if (form == "desktop") "Linux PC" else "Linux Laptop"
    form == "tablet" -> "Android Tablet"
    form == "phone" -> "Android Phone"
    form == "desktop" -> "Desktop PC"
    else -> "Laptop"
}

private fun connectFormIcon(form: String) = when (form) {
    "tv" -> Icons.Rounded.Tv
    "desktop" -> Icons.Rounded.Computer
    "phone", "tablet" -> Icons.Rounded.PhoneAndroid
    else -> Icons.Rounded.Laptop
}

@Composable
private fun TvConnectPairingBanner(
    pairing: com.music.bitchord.connect.TvConnectPairing,
    onCancel: () -> Unit,
    onDismissResult: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(TvGlass.Fill)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (pairing.status) {
            com.music.bitchord.connect.TvPairingStatus.CONNECTING -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TvActivityIndicator(size = 18.dp)
                    Text(
                        text = "Connecting to ${pairing.name}…",
                        style = TvType.Callout,
                        color = TvGlass.TextPrimary,
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                TvDialogButton(text = "Cancel", onClick = onCancel)
            }
            com.music.bitchord.connect.TvPairingStatus.WAITING -> {
                Text(
                    text = "Pairing with ${pairing.name}",
                    style = TvType.Caption.copy(fontWeight = FontWeight.W600),
                    color = TvGlass.TextSecondary,
                )
                Spacer(modifier = Modifier.height(8.dp))
                val formattedCode = remember(pairing.code) {
                    pairing.code.orEmpty().chunked(3).joinToString(" ")
                }
                Text(
                    text = formattedCode,
                    style = TvType.Title.copy(
                        fontSize = 36.sp,
                        lineHeight = 42.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 4.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = TvGlass.TextPrimary,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Check ${pairing.name} shows the same code, and tap Pair there.",
                    style = TvType.Callout,
                    color = TvGlass.TextSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(10.dp))
                TvDialogButton(text = "Cancel", onClick = onCancel)
            }
            com.music.bitchord.connect.TvPairingStatus.PAIRED -> {
                Text(
                    text = "Paired with ${pairing.name}",
                    style = TvType.Callout.copy(fontWeight = FontWeight.W600),
                    color = TvGlass.TextPrimary,
                )
            }
            com.music.bitchord.connect.TvPairingStatus.DECLINED -> {
                Text(
                    text = "${pairing.name} declined pairing.",
                    style = TvType.Callout,
                    color = TvGlass.TextSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                TvDialogButton(text = "Dismiss", onClick = onDismissResult)
            }
            com.music.bitchord.connect.TvPairingStatus.FAILED -> {
                Text(
                    text = pairing.message ?: "Couldn't pair with ${pairing.name}.",
                    style = TvType.Callout,
                    color = TvGlass.TextSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                TvDialogButton(text = "Dismiss", onClick = onDismissResult)
            }
        }
    }
}

/**
 * D-pad-accessible BitChord Connect settings, mirroring `ConnectSettingsPage.tsx`
 * from official BitChord-PC: TV discovers and pairs with phones on the network,
 * shows the 6-digit pairing code while the phone confirms, and supports manual IP.
 */
@Composable
fun TvConnectSettingsDialog(onDismiss: () -> Unit) {
    val enabled by LanConnect.enabled.collectAsStateWithLifecycle()
    val name by LanConnect.name.collectAsStateWithLifecycle()
    val devices by LanConnect.devices.collectAsStateWithLifecycle()
    val outboundPairing by LanConnect.outboundPairing.collectAsStateWithLifecycle()
    val speakerPeer by LanConnect.speakerPeer.collectAsStateWithLifecycle()
    val scanning by LanConnect.scanning.collectAsStateWithLifecycle()
    val connectError by LanConnect.error.collectAsStateWithLifecycle()

    LaunchedEffect(enabled) {
        if (enabled) LanConnect.rescan()
    }

    var renaming by remember { mutableStateOf(false) }
    var draftName by remember(name) { mutableStateOf(name) }
    var manualOpen by remember { mutableStateOf(false) }
    var manualHost by remember { mutableStateOf("") }
    var selectedPairedId by remember { mutableStateOf<String?>(null) }

    if (renaming) {
        val save = {
            LanConnect.rename(draftName.takeIf { it.isNotBlank() })
            renaming = false
        }
        TvDialog(
            title = "Rename This TV",
            message = "What phones call this TV in BitChord Connect.",
            onDismissRequest = { renaming = false },
        ) {
            TvTextField(
                value = draftName,
                onValueChange = { draftName = it.take(60) },
                placeholder = "Android TV",
                onImeAction = save,
                modifier = Modifier.tvInitialFocus(),
            )
            Spacer(modifier = Modifier.height(16.dp))
            TvDialogButton(text = "Save", onClick = save)
            Spacer(modifier = Modifier.height(6.dp))
            TvDialogButton(text = "Cancel", onClick = { renaming = false })
        }
        return
    }

    if (manualOpen) {
        val connect = {
            val trimmed = manualHost.trim()
            if (trimmed.isNotEmpty()) {
                LanConnect.connectManual(trimmed)
                manualOpen = false
            }
        }
        TvDialog(
            title = "Connect by IP",
            message = "Enter your phone's IP address (port 47231 is used by default).",
            onDismissRequest = { manualOpen = false },
        ) {
            TvTextField(
                value = manualHost,
                onValueChange = { manualHost = it },
                placeholder = "192.168.1.50 or 192.168.1.50:47231",
                onImeAction = connect,
                modifier = Modifier.tvInitialFocus(),
            )
            Spacer(modifier = Modifier.height(16.dp))
            TvDialogButton(text = "Connect", enabled = manualHost.isNotBlank(), onClick = connect)
            Spacer(modifier = Modifier.height(6.dp))
            TvDialogButton(text = "Cancel", onClick = { manualOpen = false })
        }
        return
    }

    val selectedPaired = selectedPairedId?.let { id -> devices.firstOrNull { it.id == id && it.paired } }
    if (selectedPaired != null) {
        val isSpeaker = speakerPeer == selectedPaired.id
        TvDialog(
            title = selectedPaired.name,
            message = formatConnectDeviceLabel(selectedPaired.platform, selectedPaired.form),
            onDismissRequest = { selectedPairedId = null },
        ) {
            if (selectedPaired.connected) {
                TvDialogButton(
                    text = if (isSpeaker) "Take Back to TV" else "Play on ${selectedPaired.name}",
                    initialFocus = true,
                    onClick = {
                        if (isSpeaker) LanConnect.takeBack() else LanConnect.transferTo(selectedPaired.id)
                        selectedPairedId = null
                    },
                )
                Spacer(modifier = Modifier.height(6.dp))
            }
            TvDialogButton(
                text = "Forget",
                destructive = true,
                initialFocus = !selectedPaired.connected,
                onClick = {
                    LanConnect.forget(selectedPaired.id)
                    selectedPairedId = null
                },
            )
            Spacer(modifier = Modifier.height(6.dp))
            TvDialogButton(text = "Back", onClick = { selectedPairedId = null })
        }
        return
    }

    val pairedDevices = remember(devices) { devices.filter { it.paired } }
    val foundDevices = remember(devices) { devices.filter { !it.paired } }

    TvDialog(
        title = "BitChord Connect",
        message = "Find and pair with BitChord on your phone over Wi-Fi, hotspot, or USB tether.",
        width = 560.dp,
        onDismissRequest = onDismiss,
    ) {
        val activePairing = outboundPairing
        if (activePairing != null) {
            TvConnectPairingBanner(
                pairing = activePairing,
                onCancel = LanConnect::cancelPairing,
                onDismissResult = LanConnect::clearPairingResult,
            )
        }

        val err = connectError
        if (err != null && activePairing == null) {
            TvListRow(
                title = err,
                value = "Dismiss",
                onClick = LanConnect::clearError,
            )
            Spacer(modifier = Modifier.height(8.dp))
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 310.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            item(key = "connect_enabled", contentType = "toggle") {
                TvListRow(
                    title = "Find Phones on This Network",
                    value = if (enabled) "On" else "Off",
                    modifier = Modifier.tvInitialFocus(),
                    onClick = { LanConnect.setEnabled(!enabled) },
                )
            }
            item(key = "connect_name", contentType = "info") {
                TvListRow(
                    title = "This TV's Name",
                    value = name,
                    subtitle = "Select to rename",
                    onClick = {
                        draftName = name
                        renaming = true
                    },
                )
            }

            item(key = "hdr_your_phones", contentType = "header") {
                TvListHeader("Your Phones")
            }
            if (pairedDevices.isEmpty()) {
                item(key = "paired_empty", contentType = "empty") {
                    TvListRow(
                        title = "No phones paired yet",
                        subtitle = "Open BitChord on your phone on this network, then pair it below.",
                        enabled = false,
                        onClick = {},
                    )
                }
            } else {
                items(
                    items = pairedDevices,
                    key = { "paired_${it.id}" },
                    contentType = { "paired" },
                ) { device ->
                    val status = when {
                        speakerPeer == device.id -> "Playing on ${device.name}"
                        device.connected -> {
                            val title = device.state?.takeIf { it.active && it.playing }?.track?.title
                            if (title != null) "Playing $title" else "Connected"
                        }
                        else -> "Not on this network"
                    }
                    TvListRow(
                        title = device.name,
                        subtitle = status,
                        value = if (device.connected) "Options" else "Forget",
                        leadingIcon = connectFormIcon(device.form),
                        onClick = { selectedPairedId = device.id },
                    )
                }
            }

            if (enabled) {
                item(key = "hdr_found", contentType = "header") {
                    TvListHeader("Phones on This Network")
                }
                if (foundDevices.isEmpty()) {
                    item(key = "found_empty", contentType = "empty") {
                        TvListRow(
                            title = if (scanning) "Scanning…" else "No new phones found",
                            subtitle = "Keep BitChord open on your phone, or use Connect by IP.",
                            enabled = false,
                            onClick = {},
                        )
                    }
                } else {
                    items(
                        items = foundDevices,
                        key = { "found_${it.id}" },
                        contentType = { "found" },
                    ) { device ->
                        TvListRow(
                            title = device.name,
                            subtitle = "BitChord for Android · Select to pair",
                            value = "Pair",
                            leadingIcon = connectFormIcon(device.form),
                            onClick = { LanConnect.pair(device.id) },
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (enabled) {
                TvButton(
                    text = if (scanning) "Scanning…" else "Rescan",
                    enabled = !scanning,
                    onClick = LanConnect::rescan,
                    modifier = Modifier.weight(1f),
                )
                TvButton(
                    text = "Connect by IP",
                    onClick = {
                        manualHost = ""
                        manualOpen = true
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            TvButton(
                text = "Done",
                isPrimary = true,
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * TV's Devices picker, mirroring `DevicesButton.tsx` from official BitChord-PC:
 * switch playback between This TV and connected phones, pair nearby phones,
 * or jump into Connect Settings.
 */
@Composable
fun TvConnectDevicesDialog(
    onDismiss: () -> Unit,
    onOpenSettings: (() -> Unit)? = null,
) {
    val name by LanConnect.name.collectAsStateWithLifecycle()
    val devices by LanConnect.devices.collectAsStateWithLifecycle()
    val outboundPairing by LanConnect.outboundPairing.collectAsStateWithLifecycle()
    val speakerPeer by LanConnect.speakerPeer.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        LanConnect.rescan()
    }

    val ready = remember(devices) { devices.filter { it.paired && it.connected } }
    val found = remember(devices) { devices.filter { !it.paired } }
    val away = remember(devices) { devices.filter { it.paired && !it.connected } }

    TvDialog(
        title = "Devices",
        message = "Choose where BitChord plays.",
        width = 520.dp,
        onDismissRequest = onDismiss,
    ) {
        val activePairing = outboundPairing
        if (activePairing != null) {
            TvConnectPairingBanner(
                pairing = activePairing,
                onCancel = LanConnect::cancelPairing,
                onDismissResult = LanConnect::clearPairingResult,
            )
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 310.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            item(key = "hdr_current", contentType = "header") {
                TvListHeader("Current Device")
            }
            item(key = "this_tv", contentType = "device") {
                TvListRow(
                    title = "This TV",
                    subtitle = name,
                    leadingIcon = Icons.Rounded.Tv,
                    trailingIcon = if (speakerPeer == null) Icons.Rounded.Check else null,
                    modifier = Modifier.tvInitialFocus(),
                    onClick = {
                        LanConnect.takeBack()
                        onDismiss()
                    },
                )
            }

            if (ready.isNotEmpty()) {
                item(key = "hdr_play_on", contentType = "header") {
                    TvListHeader("Play On")
                }
                items(items = ready, key = { "ready_${it.id}" }, contentType = { "device" }) { device ->
                    val active = speakerPeer == device.id
                    val subtitle = when {
                        active -> if (device.state?.playing == true) "Playing" else "Paused"
                        device.state?.active == true && device.state.playing && device.state.track != null ->
                            "Playing ${device.state.track.title}"
                        else -> "BitChord · Same network"
                    }
                    TvListRow(
                        title = device.name,
                        subtitle = subtitle,
                        leadingIcon = connectFormIcon(device.form),
                        trailingIcon = if (active) Icons.Rounded.Check else null,
                        onClick = {
                            if (!active) LanConnect.transferTo(device.id)
                            onDismiss()
                        },
                    )
                }
            }

            if (found.isNotEmpty()) {
                item(key = "hdr_found_devices", contentType = "header") {
                    TvListHeader("Phones on This Network")
                }
                items(items = found, key = { "found_${it.id}" }, contentType = { "device" }) { device ->
                    TvListRow(
                        title = device.name,
                        subtitle = "Pair to play on it",
                        value = "Pair",
                        leadingIcon = connectFormIcon(device.form),
                        onClick = { LanConnect.pair(device.id) },
                    )
                }
            }

            if (away.isNotEmpty()) {
                item(key = "hdr_away", contentType = "header") {
                    TvListHeader("Paired, Not Here")
                }
                items(items = away, key = { "away_${it.id}" }, contentType = { "device" }) { device ->
                    TvListRow(
                        title = device.name,
                        subtitle = "Open BitChord on it, on this network",
                        leadingIcon = connectFormIcon(device.form),
                        enabled = false,
                        onClick = {},
                    )
                }
            }

            if (devices.isEmpty()) {
                item(key = "devices_empty", contentType = "empty") {
                    TvListRow(
                        title = "No phones found yet",
                        subtitle = "Open BitChord on your phone on the same Wi-Fi, hotspot, or USB tether.",
                        enabled = false,
                        onClick = {},
                    )
                }
            }

            if (onOpenSettings != null) {
                item(key = "connect_settings", contentType = "action") {
                    TvListRow(
                        title = "Connect Settings",
                        subtitle = "Name, paired phones, Connect by IP",
                        onClick = onOpenSettings,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        TvDialogButton(text = "Done", onClick = onDismiss)
    }
}

/**
 * Pure scannable QR code popup shown from TV Now Playing.
 * Zero configuration/settings rows live here — all settings live under
 * TV Settings → Connections → Guest Karaoke Web.
 */
@Composable
fun TvGuestQrPopupDialog(onDismiss: () -> Unit) {
    val enabled by com.music.bitchord.data.settings.TvSettings.guestWebEnabled.collectAsStateWithLifecycle()
    val savedUrl by com.music.bitchord.data.settings.TvSettings.guestWebUrl.collectAsStateWithLifecycle()
    val karaokeUrl by com.music.bitchord.data.settings.TvSettings.karaokeServerUrl.collectAsStateWithLifecycle()
    val connected by com.music.bitchord.ui.tv.guest.TvGuestBridge.connected.collectAsStateWithLifecycle()
    val guestCount by com.music.bitchord.ui.tv.guest.TvGuestBridge.guestCount.collectAsStateWithLifecycle()
    val qrUrl by com.music.bitchord.ui.tv.guest.TvGuestBridge.qrUrl.collectAsStateWithLifecycle()

    val effectiveUrl = remember(savedUrl, karaokeUrl) {
        savedUrl.ifBlank {
            com.music.bitchord.ui.tv.guest.TvGuestBridge.deriveGuestUrlFromKaraoke(karaokeUrl)
        }
    }
    val displayQrUrl = remember(effectiveUrl, qrUrl) {
        com.music.bitchord.ui.tv.guest.TvGuestBridge.resolveQrUrl(effectiveUrl, qrUrl)
    }

    if (!enabled || displayQrUrl.isBlank()) {
        TvDialog(
            title = "Guest Karaoke",
            message = "Turn on Guest Karaoke Web in Settings → Connections so guests can scan a QR code and add songs from their phone.",
            onDismissRequest = onDismiss,
            width = 480.dp,
        ) {
            TvDialogButton(
                text = "Close",
                onClick = onDismiss,
                initialFocus = true,
                modifier = Modifier.width(220.dp),
            )
        }
        return
    }

    val statusDotColor = if (connected) Color(0xFF34D399) else Color(0xFFFBBF24)
    val statusText = when {
        connected && guestCount > 0 -> "$guestCount singing"
        connected -> "Ready for guests"
        else -> "Connecting…"
    }

    TvDialog(
        title = "Scan to Add Songs",
        message = "Point your phone camera to search songs, preview lyrics, and join the queue.",
        onDismissRequest = onDismiss,
        width = 460.dp,
    ) {
        Box(
            modifier = Modifier
                .size(204.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color.White)
                .padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            TvQrCodeView(content = displayQrUrl, size = 180.dp)
        }
        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.08f))
                .padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(statusDotColor),
            )
            Text(
                text = statusText,
                style = TvType.Caption.copy(fontWeight = FontWeight.W600),
                color = TvGlass.TextPrimary,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = displayQrUrl,
            style = TvType.Caption,
            color = TvGlass.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(18.dp))
        TvDialogButton(
            text = "Close",
            onClick = onDismiss,
            initialFocus = true,
            modifier = Modifier.width(220.dp),
        )
    }
}

private enum class GuestWebSettingsView { Main, FindServer, QrCode }

/**
 * Settings dialog for the companion `bitchord-karaoke-web` server.
 * Hosts all configuration (enable toggle, LAN auto-discovery, manual URL,
 * guest permissions, notifications, and QR preview).
 */
@Composable
fun TvGuestWebSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val enabled by com.music.bitchord.data.settings.TvSettings.guestWebEnabled.collectAsStateWithLifecycle()
    val savedUrl by com.music.bitchord.data.settings.TvSettings.guestWebUrl.collectAsStateWithLifecycle()
    val karaokeUrl by com.music.bitchord.data.settings.TvSettings.karaokeServerUrl.collectAsStateWithLifecycle()
    val allowPlayNext by com.music.bitchord.data.settings.TvSettings.guestAllowPlayNext.collectAsStateWithLifecycle()
    val playNextLimit by com.music.bitchord.data.settings.TvSettings.guestPlayNextLimit.collectAsStateWithLifecycle()
    val showToasts by com.music.bitchord.data.settings.TvSettings.guestShowToasts.collectAsStateWithLifecycle()
    val connected by com.music.bitchord.ui.tv.guest.TvGuestBridge.connected.collectAsStateWithLifecycle()
    val guestCount by com.music.bitchord.ui.tv.guest.TvGuestBridge.guestCount.collectAsStateWithLifecycle()
    val lastError by com.music.bitchord.ui.tv.guest.TvGuestBridge.lastError.collectAsStateWithLifecycle()

    val effectiveUrl = remember(savedUrl, karaokeUrl) {
        savedUrl.ifBlank {
            com.music.bitchord.ui.tv.guest.TvGuestBridge.deriveGuestUrlFromKaraoke(karaokeUrl)
        }
    }
    var view by remember { mutableStateOf(GuestWebSettingsView.Main) }

    when (view) {
        GuestWebSettingsView.QrCode -> {
            TvGuestQrPopupDialog(onDismiss = { view = GuestWebSettingsView.Main })
            return
        }
        GuestWebSettingsView.FindServer -> {
            TvGuestWebFindServerDialog(
                initialUrl = effectiveUrl,
                derivedKaraokeUrl = com.music.bitchord.ui.tv.guest.TvGuestBridge.deriveGuestUrlFromKaraoke(karaokeUrl),
                onSelectServer = { server ->
                    com.music.bitchord.data.settings.TvSettings.setGuestWebUrl(server.url)
                    com.music.bitchord.data.settings.TvSettings.setGuestWebEnabled(true)
                    view = GuestWebSettingsView.Main
                },
                onSaveManual = { raw ->
                    com.music.bitchord.data.settings.TvSettings.setGuestWebUrl(raw)
                    com.music.bitchord.data.settings.TvSettings.setGuestWebEnabled(true)
                    view = GuestWebSettingsView.Main
                },
                onClear = {
                    com.music.bitchord.data.settings.TvSettings.setGuestWebUrl("")
                    view = GuestWebSettingsView.Main
                },
                onBack = { view = GuestWebSettingsView.Main },
            )
            return
        }
        GuestWebSettingsView.Main -> Unit
    }

    val statusText = when {
        !enabled -> "Off"
        effectiveUrl.isBlank() -> "No server selected yet"
        connected && guestCount > 0 -> "Connected · $guestCount singing"
        connected -> "Connected · Ready for guests"
        lastError != null -> "Connecting… ($lastError)"
        else -> "Connecting…"
    }

    TvDialog(
        title = "Guest Karaoke Web",
        message = statusText,
        onDismissRequest = onDismiss,
        width = 540.dp,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 300.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item(key = "guest_toggle", contentType = "toggle") {
                TvListRow(
                    title = "Enable Guest Karaoke Web",
                    value = if (enabled) "On" else "Off",
                    modifier = Modifier.tvInitialFocus(),
                    onClick = { com.music.bitchord.data.settings.TvSettings.setGuestWebEnabled(!enabled) },
                )
            }
            item(key = "guest_server", contentType = "server") {
                val hostLabel = remember(effectiveUrl) {
                    if (effectiveUrl.isBlank()) "Find on Wi-Fi"
                    else effectiveUrl.removePrefix("http://").removePrefix("https://").trimEnd('/')
                }
                TvListRow(
                    title = "Guest Web Server",
                    subtitle = "Automatically searches your local network",
                    value = hostLabel,
                    onClick = { view = GuestWebSettingsView.FindServer },
                )
            }
            item(key = "guest_play_next", contentType = "toggle") {
                TvListRow(
                    title = "Allow \"Play Next\"",
                    value = if (allowPlayNext) "On" else "Off",
                    onClick = {
                        com.music.bitchord.data.settings.TvSettings.setGuestAllowPlayNext(!allowPlayNext)
                    },
                )
            }
            if (allowPlayNext) {
                item(key = "guest_play_next_limit", contentType = "option") {
                    TvListRow(
                        title = "Play Next Limit per Guest",
                        subtitle = "All must finish playing before adding more",
                        value = if (playNextLimit == 1) "1 song" else "$playNextLimit songs",
                        onClick = {
                            val next = if (playNextLimit >= 5) 1 else playNextLimit + 1
                            com.music.bitchord.data.settings.TvSettings.setGuestPlayNextLimit(next)
                        },
                    )
                }
            }
            item(key = "guest_toasts", contentType = "toggle") {
                TvListRow(
                    title = "Guest Notifications",
                    value = if (showToasts) "On" else "Off",
                    onClick = { com.music.bitchord.data.settings.TvSettings.setGuestShowToasts(!showToasts) },
                )
            }
            item(key = "guest_show_qr", contentType = "action") {
                TvListRow(
                    title = "Show QR Code",
                    subtitle = "Let guests scan to open the web app",
                    value = "Open",
                    enabled = enabled && effectiveUrl.isNotBlank(),
                    onClick = { view = GuestWebSettingsView.QrCode },
                )
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        TvDialogButton(text = "Done", onClick = onDismiss)
    }
}

@Composable
private fun TvGuestWebFindServerDialog(
    initialUrl: String,
    derivedKaraokeUrl: String,
    onSelectServer: (com.music.bitchord.ui.tv.guest.DiscoveredGuestWebServer) -> Unit,
    onSaveManual: (String) -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var searchEpoch by remember { mutableIntStateOf(0) }
    var discovery by remember {
        mutableStateOf(
            com.music.bitchord.ui.tv.guest.GuestWebDiscoveryState(
                scanning = true,
                scanned = 0,
                total = 0,
                servers = emptyList(),
            ),
        )
    }
    var showManualInput by remember { mutableStateOf(false) }
    var manualHost by remember(initialUrl) { mutableStateOf(initialUrl) }

    val extraCandidates = remember(initialUrl, derivedKaraokeUrl) {
        listOfNotNull(
            initialUrl.takeIf { it.isNotBlank() },
            derivedKaraokeUrl.takeIf { it.isNotBlank() && it != initialUrl },
        )
    }

    LaunchedEffect(searchEpoch, extraCandidates) {
        discovery = com.music.bitchord.ui.tv.guest.GuestWebDiscoveryState(
            scanning = true,
            scanned = 0,
            total = 0,
            servers = emptyList(),
        )
        com.music.bitchord.ui.tv.guest.GuestWebDiscovery.discover(
            context = context,
            extraCandidateUrls = extraCandidates,
        ).collect { state ->
            discovery = state
        }
    }

    LaunchedEffect(discovery.scanning, discovery.servers.isEmpty()) {
        if (!discovery.scanning && discovery.servers.isEmpty()) {
            showManualInput = true
        }
    }

    val saveManual = {
        val cleaned = manualHost.trim()
        if (cleaned.isNotEmpty()) onSaveManual(cleaned)
    }

    TvDialog(
        title = "Find Guest Web Server",
        message = "Searching your local network for Guest Karaoke Web servers.",
        onDismissRequest = onBack,
        width = 512.dp,
    ) {
        if (discovery.scanning) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(bottom = 14.dp),
            ) {
                TvActivityIndicator(size = 18.dp)
                Text(
                    text = if (discovery.total > 0) {
                        "Searching local network… (${discovery.scanned}/${discovery.total})"
                    } else {
                        "Searching local network…"
                    },
                    style = TvType.Callout,
                    color = TvGlass.TextSecondary,
                )
            }
        }

        if (discovery.servers.isNotEmpty()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 200.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                items(
                    items = discovery.servers,
                    key = { it.url },
                    contentType = { "guest_server" },
                ) { server ->
                    val isCurrent = server.url == initialUrl
                    val subtitle = if (server.tvConnected) {
                        "Connected · ${server.latencyMs} ms"
                    } else {
                        "Ready · ${server.latencyMs} ms"
                    }
                    TvListRow(
                        title = "${server.host}:${server.port}",
                        subtitle = subtitle,
                        trailingIcon = if (isCurrent) Icons.Rounded.Check else null,
                        modifier = if (server == discovery.servers.first() && !showManualInput) {
                            Modifier.tvInitialFocus()
                        } else {
                            Modifier
                        },
                        onClick = { onSelectServer(server) },
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
        } else if (!discovery.scanning) {
            Text(
                text = "No Guest Karaoke Web servers found on your network. Enter a host or IP below.",
                style = TvType.Callout,
                color = TvGlass.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 14.dp),
            )
        }

        if (showManualInput) {
            TvTextField(
                value = manualHost,
                onValueChange = { manualHost = it },
                placeholder = "192.168.1.50:8766 or https://…",
                onImeAction = saveManual,
                modifier = if (discovery.servers.isEmpty()) Modifier.tvInitialFocus() else Modifier,
            )
            Spacer(modifier = Modifier.height(10.dp))
            TvDialogButton(
                text = "Save Host",
                enabled = manualHost.isNotBlank(),
                onClick = saveManual,
            )
            Spacer(modifier = Modifier.height(6.dp))
        } else {
            TvDialogButton(
                text = "Enter Manually",
                onClick = { showManualInput = true },
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        TvDialogButton(
            text = "Search Again",
            enabled = !discovery.scanning,
            onClick = { searchEpoch++ },
        )
        if (initialUrl.isNotBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            TvDialogButton(
                text = "Clear Server",
                destructive = true,
                onClick = onClear,
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        TvDialogButton(text = "Back", onClick = onBack)
    }
}
