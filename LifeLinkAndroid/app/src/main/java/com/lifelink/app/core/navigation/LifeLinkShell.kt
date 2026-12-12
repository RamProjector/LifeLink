package com.lifelink.app.core.navigation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Assignment
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VolunteerActivism
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lifelink.app.R
import com.lifelink.app.core.auth.RoleSwitcher
import com.lifelink.app.core.auth.UserRole
import com.lifelink.app.core.ui.LifeLinkEmptyState
import com.lifelink.app.core.ui.LifeLinkFeedbackLevel
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.core.ui.theme.ThemeMode
import com.lifelink.app.domain.RequestHistoryItem
import com.lifelink.app.domain.UpdateItem
import com.lifelink.app.feature.activeRequest.ActiveRequestScreen
import com.lifelink.app.feature.auth.LegalDocument
import com.lifelink.app.feature.auth.LegalDocumentDialog
import com.lifelink.app.feature.auth.PrivacyPolicyPhilippines
import com.lifelink.app.feature.auth.TermsAndConditionsPhilippines
import com.lifelink.app.feature.donor.BecomeDonorAction
import com.lifelink.app.feature.donor.BecomeDonorScreen
import com.lifelink.app.feature.donor.BecomeDonorUiState
import com.lifelink.app.feature.donor.DonorAction
import com.lifelink.app.feature.donor.DonorRequestMapScreen
import com.lifelink.app.feature.donor.DonorScreen
import com.lifelink.app.feature.donor.DonorUiState
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestAction
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestScreen
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestUiState
import com.lifelink.app.feature.privacy.ConversationScreen
import com.lifelink.app.feature.privacy.DonorMapScreen
import com.lifelink.app.feature.privacy.MessagingScreen
import com.lifelink.app.feature.privacy.PrivacyAction
import com.lifelink.app.feature.privacy.PrivacyUiState
import com.lifelink.app.feature.updates.UpdatesScreen
import com.lifelink.app.feature.updates.UpdatesUiState

private enum class ShellTab(val label: String) {
    HOME("Home"),
    REQUESTS("Requests"),
    MAP("Donors"),
    UPDATES("Chats"),
    SETTINGS("Settings"),
}

private fun ShellTab.labelFor(role: UserRole): String =
    when {
        role == UserRole.DONOR && this == ShellTab.REQUESTS -> "Available Requests"
        role == UserRole.DONOR && this == ShellTab.MAP -> "Map"
        role == UserRole.DONOR && this == ShellTab.UPDATES -> "Messages"
        else -> label
    }

private enum class SettingsSection(val label: String) {
    ACCOUNT("Account"),
    NOTIFICATIONS("Notifications"),
    PRIVACY("Privacy, Safety & Legal"),
    THEME("Theme"),
    HELP("Help & FAQ"),
}

/**
 * Renders account navigation and routes requester and donor actions to their screens.
 *
 * Opening a conversation records the request and donor IDs and shows [ConversationScreen],
 * which dispatches [PrivacyAction.OpenConversation] itself on composition (and after
 * process-death restoration); closing it returns to the screen that opened it.
 */
// This root composable intentionally coordinates shared navigation and saveable shell state.
// Keep feature UI in destination composables; extract routing/state only when ownership can move safely.
@Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount", "LongParameterList")
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3WindowSizeClassApi::class)
@Composable
fun LifeLinkShell(
    state: EmergencyRequestUiState,
    onAction: (EmergencyRequestAction) -> Unit,
    donorState: DonorUiState,
    onDonorAction: (DonorAction) -> Unit,
    becomeDonorState: BecomeDonorUiState,
    onBecomeDonorAction: (BecomeDonorAction) -> Unit,
    privacyState: PrivacyUiState,
    onPrivacyAction: (PrivacyAction) -> Unit,
    role: UserRole,
    onSwitchRole: () -> Unit,
    accountEmail: String,
    accountUserId: String,
    accountDisplayName: String,
    profileSaving: Boolean,
    profileMessage: String?,
    onSaveProfile: (String) -> Unit,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    onRequestPasswordReset: ((String) -> Unit) -> Unit,
    onSignOut: () -> Unit,
    updates: List<UpdateItem>,
    updatesState: UpdatesUiState = UpdatesUiState(),
    onUpdateRead: (String) -> Unit,
    onMarkAllUpdatesRead: () -> Unit,
    onRefreshUpdates: () -> Unit = {},
    notificationOpenUpdates: Boolean = false,
    notificationRequestId: String? = null,
    onRequestEmailChange: (String, (String) -> Unit) -> Unit = { _, showMessage ->
        showMessage("Email changes are not available right now.")
    },
    onChangePassword: (String, String, (String, Boolean) -> Unit) -> Unit = { _, _, showResult ->
        showResult("Password changes are not available right now.", false)
    },
) {
    val context = LocalContext.current
    val welcomePrefs = context.getSharedPreferences("lifelink_welcome", 0)
    val screenStateHolder = rememberSaveableStateHolder()
    var showRequest by rememberSaveable { mutableStateOf(false) }
    var showActive by rememberSaveable { mutableStateOf(false) }
    // Separate donor-profile flow: opt in to donating after account creation.
    var showBecomeDonor by rememberSaveable { mutableStateOf(false) }
    var showNotifications by rememberSaveable { mutableStateOf(false) }
    // The in-app conversation was previously unreachable: ConversationScreen and
    // PrivacyViewModel.openConversation existed, but nothing navigated to them.
    // This flag is the single entry point for both the requester (from a contact
    // card) and the donor (from an accepted request).
    var showConversation by rememberSaveable { mutableStateOf(false) }
    var conversationRequestId by rememberSaveable { mutableStateOf("") }
    var conversationDonorId by rememberSaveable { mutableStateOf("") }
    var conversationOpenedFromDonor by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableStateOf(ShellTab.HOME) }
    var selectedDonorRequestId by rememberSaveable(accountUserId, role) { mutableStateOf<String?>(null) }
    val closeConversation = {
        // Restore the exact workspace that opened this conversation. Assign both
        // states explicitly so a stale donor flag cannot leak into requester flows
        // (or leave a donor returning to the shell after system Back).
        if (conversationOpenedFromDonor) tab = ShellTab.REQUESTS
        showConversation = false
        conversationOpenedFromDonor = false
    }
    val openConversationFrom: (String, String, Boolean) -> Unit = { requestId, donorId, fromDonor ->
        conversationRequestId = requestId
        conversationDonorId = donorId
        conversationOpenedFromDonor = fromDonor
        if (fromDonor) tab = ShellTab.REQUESTS
        showConversation = true
    }
    val openConversation: (String, String) -> Unit = { requestId, donorId ->
        openConversationFrom(requestId, donorId, false)
    }
    val openDonorConversation: (String, String) -> Unit = { requestId, donorId ->
        openConversationFrom(requestId, donorId, true)
    }
    var showStart by rememberSaveable(accountUserId) {
        mutableStateOf(
            accountUserId.isNotBlank() && !welcomePrefs.getBoolean("seen_$accountUserId", false),
        )
    }
    LaunchedEffect(role, accountUserId) {
        // Both roles share the same primary navigation. The role changes the
        // Home and Available Requests content rather than opening a second workspace.
        tab = ShellTab.HOME
        showStart = false
        showRequest = false
        showActive = false
        showBecomeDonor = false
        showNotifications = false
        showConversation = false
    }
    val markWelcomeSeen = {
        if (accountUserId.isNotBlank()) welcomePrefs.edit().putBoolean("seen_$accountUserId", true).apply()
        showStart = false
    }
    val selectShellTab: (ShellTab) -> Unit = { destination ->
        markWelcomeSeen()
        tab = destination
    }
    // Route changes must close any competing overlay. This keeps a stale request,
    // notification, or conversation flag from masking the donor workspace.
    val openDonorWorkspace = {
        markWelcomeSeen()
        tab = ShellTab.HOME
    }
    LaunchedEffect(notificationRequestId) {
        notificationRequestId?.takeIf { it.isNotBlank() }?.let { destination ->
            showStart = false
            when {
                destination.startsWith("conversation:") -> {
                    showActive = false
                    showNotifications = false
                    tab = ShellTab.UPDATES
                }
                destination.startsWith("request:") -> {
                    showActive = true
                    onAction(EmergencyRequestAction.OpenRequest(destination.substringAfter("request:").substringBefore("|")))
                }
                else -> {
                    showActive = true
                    onAction(EmergencyRequestAction.OpenRequest(destination))
                }
            }
        }
    }
    LaunchedEffect(notificationOpenUpdates) {
        if (notificationOpenUpdates) {
            showStart = false
            showNotifications = true
        }
    }

    if (showStart) {
        StartContent(
            role = role,
            hasActiveRequest = state.hasActiveRequest,
            canCreateRequest = state.historyLoaded &&
                !state.historyRefreshing &&
                state.historyError == null &&
                !state.hasActiveRequest,
            onGetStarted = markWelcomeSeen,
            onCreateRequest = {
                markWelcomeSeen()
                showRequest = true
            },
            onOpenActiveRequest = {
                markWelcomeSeen()
                showActive = true
            },
            onOpenDonor = openDonorWorkspace,
        )
        return
    }
    if (showConversation && conversationRequestId.isNotBlank() && conversationDonorId.isNotBlank()) {
        BackHandler { closeConversation() }
        ConversationScreen(
            state = privacyState,
            requestId = conversationRequestId,
            donorId = conversationDonorId,
            currentUserId = accountUserId,
            participantName = privacyState.participantName.orEmpty(),
            participantRole = if (conversationOpenedFromDonor) "requester" else "donor",
            onAction = onPrivacyAction,
            onBack = { closeConversation() },
        )
        return
    }
    if (showNotifications) {
        BackHandler { showNotifications = false }
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            UpdatesScreen(
                updates = updates,
                onOpen = { update ->
                    onUpdateRead(update.id)
                    showNotifications = false
                    update.requestId?.let {
                        onAction(EmergencyRequestAction.OpenRequest(it))
                        showActive = true
                    }
                },
                onMarkAllRead = onMarkAllUpdatesRead,
                onBack = { showNotifications = false },
                state = updatesState,
                onRetry = onRefreshUpdates,
            )
        }
        return
    }
    if (showRequest) {
        EmergencyRequestScreen(
            state = state,
            onAction = onAction,
            onExit = {
                showRequest = false
                tab = ShellTab.HOME
            },
        )
        return
    }
    if (showActive && state.activeRequest != null) {
        val activeRequestId = state.activeRequest.requestId
        BackHandler { showActive = false }
        ActiveRequestScreen(
            state = state,
            requestDetails = state.requestHistory.firstOrNull { it.requestId == activeRequestId },
            onAction = onAction,
            onBack = { showActive = false },
            onReviewContacts = {
                // Donor discovery belongs on the GPS map. The active-request screen
                // remains the place for request-scoped contact management.
                onAction(EmergencyRequestAction.ShowContactResults(activeRequestId))
                showActive = false
                showRequest = false
                tab = ShellTab.MAP
            },
        )
        return
    }
    if (showBecomeDonor) {
        BackHandler { showBecomeDonor = false }
        BecomeDonorScreen(
            state = becomeDonorState,
            onAction = onBecomeDonorAction,
            onBack = { showBecomeDonor = false },
        )
        return
    }
    BackHandler(enabled = tab != ShellTab.HOME) { tab = ShellTab.HOME }
    val unreadUpdates = updates.count { !it.isRead }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val windowSize = WindowSizeClass.calculateFromSize(DpSize(maxWidth, maxHeight))
        // Keep phone and unfolded-phone windows on bottom navigation; reserve the rail for expanded layouts.
        val useRail = maxWidth >= 840.dp
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                if (tab != ShellTab.MAP) {
                    Row(
                        Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            modifier = Modifier.size(36.dp),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Image(
                                    painter = painterResource(R.drawable.lifelink_icon),
                                    contentDescription = "LifeLink app",
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        Text(
                            tab.labelFor(role),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .testTag(if (tab == ShellTab.SETTINGS) "settings-screen-title" else "shell-screen-title"),
                        )
                        Spacer(Modifier.weight(1f))
                        IconButton(
                            onClick = { showNotifications = true },
                            modifier = Modifier.testTag("open-notifications"),
                        ) {
                            BadgedBox(badge = {
                                if (unreadUpdates > 0) {
                                    Badge { Text(if (unreadUpdates > 99) "99+" else unreadUpdates.toString()) }
                                }
                            }) {
                                Icon(
                                    Icons.Default.NotificationsNone,
                                    contentDescription = if (unreadUpdates > 0) "$unreadUpdates unread notifications" else "Notifications",
                                )
                            }
                        }
                        IconButton(
                            onClick = { tab = ShellTab.SETTINGS },
                            modifier = Modifier.testTag("open-profile"),
                        ) {
                            Icon(Icons.Default.Person, contentDescription = "Open profile")
                        }
                    }
                }
            },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                        ShellTab.entries.forEach { destination ->
                            ShellNavigationBarItem(destination, tab == destination, role) {
                                selectShellTab(destination)
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                if (useRail) {
                    NavigationRail(
                        modifier = Modifier.fillMaxHeight().testTag("navigation-rail"),
                        containerColor = MaterialTheme.colorScheme.surface,
                    ) {
                        ShellTab.entries.forEach { destination ->
                            NavigationRailItem(
                                selected = tab == destination,
                                onClick = { selectShellTab(destination) },
                                icon = { ShellNavigationIcon(destination, role) },
                                label = { Text(destination.labelFor(role), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.testTag("nav-${destination.name}"),
                            )
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    val destinationModifier =
                        if (tab == ShellTab.MAP) {
                            Modifier.fillMaxSize()
                        } else {
                            Modifier.widthIn(
                                max = when (windowSize.widthSizeClass) {
                                    WindowWidthSizeClass.Compact -> 840.dp
                                    WindowWidthSizeClass.Medium -> 960.dp
                                    else -> 1_120.dp
                                },
                            ).fillMaxSize()
                        }
                    screenStateHolder.SaveableStateProvider("tab-${tab.name}") {
                        Surface(destinationModifier, color = MaterialTheme.colorScheme.background) {
                            when (tab) {
                                ShellTab.HOME ->
                                    HomeContent(
                                        state = state,
                                        donorState = donorState,
                                        role = role,
                                        onCreate = { showRequest = true },
                                        onActive = { showActive = true },
                                        updates = updates,
                                        onRequests = { tab = ShellTab.REQUESTS },
                                        onDonorAction = onDonorAction,
                                        onOpenDonorConversation = openDonorConversation,
                                        onOpenUpdate = { update ->
                                            onUpdateRead(update.id)
                                            update.requestId?.let { requestId ->
                                                onAction(EmergencyRequestAction.OpenRequest(requestId))
                                                showActive = true
                                            } ?: run { showNotifications = true }
                                        },
                                        onRefreshHistory = {
                                            onAction(EmergencyRequestAction.RefreshHistory)
                                        },
                                    )
                                ShellTab.REQUESTS ->
                                    if (role == UserRole.DONOR) {
                                        DonorScreen(
                                            state = donorState,
                                            onAction = onDonorAction,
                                            onBack = { tab = ShellTab.HOME },
                                            onOpenConversation = openDonorConversation,
                                            selectedTabKey = "REQUESTS",
                                            embeddedInShell = true,
                                            highlightRequestId = selectedDonorRequestId,
                                            onOpenRequestMap = { requestId ->
                                                selectedDonorRequestId = requestId
                                                tab = ShellTab.MAP
                                            },
                                        )
                                    } else {
                                        RequestsContent(
                                            state = state,
                                            accountUserId = accountUserId,
                                            onAction = onAction,
                                            onCreate = { showRequest = true },
                                            onActive = { showActive = true },
                                        )
                                    }
                                ShellTab.MAP ->
                                    if (role == UserRole.DONOR) {
                                        DonorRequestMapScreen(
                                            state = donorState,
                                            onAction = onDonorAction,
                                            onOpenRequests = { requestId ->
                                                selectedDonorRequestId = requestId
                                                tab = ShellTab.REQUESTS
                                            },
                                            embeddedInShell = true,
                                            initialSelectedRequestId = selectedDonorRequestId,
                                            onSelectionChanged = { selectedDonorRequestId = it },
                                        )
                                    } else {
                                        DonorMapScreen(
                                            state = privacyState,
                                            onAction = onPrivacyAction,
                                            onBack = null,
                                            eligibleDonors = state.discoveredDonors,
                                            onRequestChat = state.activeRequest?.requestId?.let { requestId ->
                                                { donor -> openConversation(requestId, donor.donorId) }
                                            },
                                            centerLatitude = state.draft.requesterLatitude,
                                            centerLongitude = state.draft.requesterLongitude,
                                            requestId = state.activeRequest?.requestId,
                                        )
                                    }
                                ShellTab.UPDATES ->
                                    MessagingScreen(
                                        state = privacyState,
                                        onAction = onPrivacyAction,
                                        onOpenConversation = openConversation,
                                        currentUserId = accountUserId,
                                        useListDetailLayout = windowSize.widthSizeClass == WindowWidthSizeClass.Expanded,
                                        targetConversationId = notificationRequestId
                                            ?.takeIf { it.startsWith("conversation:") }
                                            ?.substringAfter("conversation:")
                                            ?.substringBefore("|"),
                                        targetConversationEventId = notificationRequestId
                                            ?.takeIf { it.startsWith("conversation:") }
                                            ?.substringAfter("|"),
                                    )
                                ShellTab.SETTINGS ->
                                    SettingsContent(
                                        role,
                                        accountEmail,
                                        accountDisplayName,
                                        profileSaving,
                                        profileMessage,
                                        onSaveProfile,
                                        onRequestEmailChange,
                                        onChangePassword,
                                        themeMode,
                                        onThemeModeChange,
                                        onRequestPasswordReset,
                                        onSwitchRole,
                                        onBecomeDonor = {
                                            showStart = false
                                            showBecomeDonor = true
                                        },
                                        expandedLayout = windowSize.widthSizeClass == WindowWidthSizeClass.Expanded,
                                        onSignOut = onSignOut,
                                        donorProfileExists = becomeDonorState.optedIn,
                                        donorProfileResolved = !becomeDonorState.loading &&
                                            becomeDonorState.messageLevel != LifeLinkFeedbackLevel.Error,
                                    )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Renders one labelled top-level destination in the app navigation. */
@Composable
private fun RowScope.ShellNavigationBarItem(
    tab: ShellTab,
    selected: Boolean,
    role: UserRole,
    onClick: () -> Unit,
) {
    val isPrimaryMap = tab == ShellTab.MAP
    NavigationBarItem(
        selected = selected,
        onClick = onClick,
        icon = {
            if (isPrimaryMap) {
                // The map is LifeLink's core matching surface, so give the centered
                // destination a clear visual anchor without changing navigation order.
                Surface(
                    modifier = Modifier.size(48.dp).testTag("primary-map-destination"),
                    shape = CircleShape,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer,
                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimaryContainer,
                    tonalElevation = if (selected) 3.dp else 1.dp,
                    shadowElevation = if (selected) 3.dp else 0.dp,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        ShellNavigationIcon(tab, role, size = 25.dp)
                    }
                }
            } else {
                ShellNavigationIcon(tab, role)
            }
        },
        label = {
            Text(
                tab.labelFor(role),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (isPrimaryMap) FontWeight.Bold else FontWeight.Medium,
            )
        },
        modifier = Modifier.weight(1f).testTag("nav-${tab.name}"),
    )
}

/** Renders a consistent navigation icon with optional emphasis for the primary map destination. */
@Composable
private fun ShellNavigationIcon(
    tab: ShellTab,
    role: UserRole,
    size: androidx.compose.ui.unit.Dp = 24.dp,
) {
    val icon =
        when (tab) {
            ShellTab.HOME -> Icons.Default.Home
            ShellTab.REQUESTS -> if (role == UserRole.DONOR) Icons.Default.VolunteerActivism else Icons.AutoMirrored.Filled.Assignment
            ShellTab.MAP -> Icons.Default.Map
            ShellTab.UPDATES -> Icons.AutoMirrored.Filled.Chat
            ShellTab.SETTINGS -> Icons.Default.Settings
        }
    Icon(icon, contentDescription = null, modifier = Modifier.size(size))
}

/** Shows request history with actions to create, resume, or view the current request. */
@Suppress("CyclomaticComplexMethod", "LongMethod")
@Composable
private fun RequestsContent(
    state: EmergencyRequestUiState,
    accountUserId: String,
    onAction: (EmergencyRequestAction) -> Unit,
    onCreate: () -> Unit,
    onActive: () -> Unit,
) {
    // Persist only the stable identity; resolve details from the latest repository-backed
    // history so activity recreation and background refreshes cannot leave a stale snapshot.
    var selectedRequestId by rememberSaveable(accountUserId) { mutableStateOf<String?>(null) }
    val selectedRequest = selectedRequestId?.let { requestId ->
        state.requestHistory.firstOrNull { it.requestId == requestId }
    }
    var searchQuery by rememberSaveable(accountUserId) { mutableStateOf("") }
    var historyFilter by rememberSaveable(accountUserId) { mutableStateOf("All") }
    val terminalStatuses = remember {
        setOf(
            com.lifelink.app.domain.ActiveRequestStatus.FULFILLED,
            com.lifelink.app.domain.ActiveRequestStatus.EXPIRED,
            com.lifelink.app.domain.ActiveRequestStatus.CANCELLED,
        )
    }
    val visibleHistory = state.requestHistory.filter { request ->
        val query = searchQuery.trim().lowercase()
        val matchesQuery = query.isBlank() ||
            listOfNotNull(
                request.requestId,
                request.bloodType,
                request.urgency,
                request.facilityName,
                request.area,
                request.status.label,
            ).any { it.lowercase().contains(query) }
        val matchesFilter = when (historyFilter) {
            "Active" -> request.status !in terminalStatuses
            "Past" -> request.status in terminalStatuses
            else -> true
        }
        matchesQuery && matchesFilter
    }
    selectedRequest?.let { request ->
        BackHandler { selectedRequestId = null }
        RequestHistoryDetailScreen(
            request = request,
            onBack = { selectedRequestId = null },
            onOpenStatus = {
                selectedRequestId = null
                onAction(EmergencyRequestAction.OpenRequest(request.requestId))
            },
        )
        return
    }
    val showEmptyHistory = state.historyLoaded &&
        visibleHistory.isEmpty() &&
        !state.historyRefreshing &&
        state.historyError == null
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.widthIn(max = 960.dp)
                .fillMaxSize()
                .align(Alignment.TopCenter)
                .testTag("request-history"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            state.editError?.let { error ->
                item {
                    Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
            item {
                if (state.activeRequest != null) {
                    ActiveRequestSummary(state, onActive)
                } else {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                if (!state.historyLoaded || state.historyRefreshing) {
                                    "Loading your requests…"
                                } else if (state.historyError !=
                                    null
                                ) {
                                    "Requests unavailable"
                                } else {
                                    "No active request"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                if (state.historyRefreshing ||
                                    state.historyError != null
                                ) {
                                    "Your saved requests will appear after they load."
                                } else {
                                    "When you need blood, start with the type, amount, and location."
                                },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            item {
                if (state.hasActiveRequest) {
                    OutlinedButton(
                        onClick = onActive,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    ) {
                        Text("Manage active request", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Button(
                        onClick = onCreate,
                        enabled = state.historyLoaded && !state.historyRefreshing && state.historyError == null,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Icon(Icons.Default.Add, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Create emergency request", fontWeight = FontWeight.SemiBold)
                    }
                    if (!state.historyLoaded || state.historyRefreshing || state.historyError != null) {
                        Text(
                            if (!state.historyLoaded || state.historyRefreshing) {
                                "Checking request status before allowing a new request."
                            } else {
                                "Refresh your request history before starting another request."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Request history",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f).semantics { heading() },
                    )
                    // The header action is always a refresh; the error card below owns the single
                    // "Retry" affordance so the screen never shows two identically-labelled actions.
                    TextButton(onClick = { onAction(EmergencyRequestAction.RefreshHistory) }, enabled = !state.historyRefreshing) {
                        Text(if (state.historyRefreshing) "Refreshing…" else "Refresh")
                    }
                }
            }
            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth().testTag("request-history-search"),
                    label = { Text("Search requests") },
                    placeholder = { Text("Blood type, facility, status, or ID") },
                    trailingIcon = {
                        if (searchQuery.isNotBlank()) {
                            IconButton(
                                onClick = { searchQuery = "" },
                                modifier = Modifier.testTag("clear-request-history-search"),
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    singleLine = true,
                )
            }
            item {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .testTag("request-history-filters")
                        .semantics { paneTitle = "Request history filters" },
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf("All", "Active", "Past").forEach { filter ->
                        FilterChip(
                            selected = historyFilter == filter,
                            onClick = { historyFilter = filter },
                            label = { Text(filter) },
                            modifier = Modifier.testTag("request-filter-${filter.lowercase()}"),
                        )
                    }
                }
            }
            val activeFilterCount =
                (if (historyFilter != "All") 1 else 0) +
                    (if (searchQuery.isNotBlank()) 1 else 0)
            if (activeFilterCount > 0) {
                item {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "$activeFilterCount active ${if (activeFilterCount == 1) "filter" else "filters"}",
                            modifier = Modifier
                                .weight(1f)
                                .testTag("request-history-filter-summary")
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(
                            onClick = {
                                historyFilter = "All"
                                searchQuery = ""
                            },
                        ) { Text("Clear filters") }
                    }
                }
            }
            item {
                Text(
                    "${visibleHistory.size} ${if (visibleHistory.size == 1) "request" else "requests"} found",
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("request-history-result-count")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            state.historyError?.let { error ->
                item {
                    Card(
                        Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    ) {
                        Row(
                            Modifier.padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.Error,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                error,
                                modifier = Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(
                                onClick = { onAction(EmergencyRequestAction.RefreshHistory) },
                                enabled = !state.historyRefreshing,
                            ) { Text("Retry") }
                        }
                    }
                }
            }
            if (showEmptyHistory) {
                item {
                    LifeLinkEmptyState(
                        icon = Icons.AutoMirrored.Filled.Assignment,
                        title = if (state.requestHistory.isEmpty() && activeFilterCount == 0) {
                            "No requests yet"
                        } else {
                            "No requests match these filters"
                        },
                        body = if (state.requestHistory.isEmpty() && activeFilterCount == 0) {
                            "Your request history will appear here after you create your first request."
                        } else {
                            "Clear the active filters or try a different search term."
                        },
                    )
                }
            }
            items(visibleHistory, key = { it.requestId }) { request ->
                RequestHistoryCard(
                    request = request,
                    onOpen = { selectedRequestId = request.requestId },
                    onRepost = {
                        onAction(EmergencyRequestAction.RepostRequest(request.requestId))
                    },
                    reposting = state.repostInFlight,
                )
            }
        }
    }
}

/** Summarizes a saved request and labels terminal requests as past requests. */
@Composable
private fun RequestHistoryCard(
    request: RequestHistoryItem,
    onOpen: () -> Unit,
    onRepost: () -> Unit,
    reposting: Boolean,
) {
    Card(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = "View request details", onClick = onOpen)
            .testTag("request-history-${request.requestId}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        request.status.label,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "Request ${request.requestId.take(12)}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                RequestHistoryStateLabel(request)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            RequestHistoryMetadata(request)
            Text(
                "View details",
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelLarge,
            )
            RequestHistoryRepostButton(request, reposting, onRepost)
        }
    }
}

@Composable
private fun RequestHistoryStateLabel(request: RequestHistoryItem) {
    val isPast = request.isPastRequest()
    Surface(
        color = if (isPast) {
            MaterialTheme.colorScheme.surfaceContainerHighest
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            if (isPast) "Past" else "Active",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            color = if (isPast) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer
            },
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun RequestHistoryMetadata(request: RequestHistoryItem) {
    request.createdAt?.takeIf { it.isNotBlank() }?.let {
        Text("Created $it", style = MaterialTheme.typography.bodySmall)
    }
    request.expiresAt?.takeIf { it.isNotBlank() }?.let {
        Text("Response deadline $it", style = MaterialTheme.typography.bodySmall)
    }
    Text(request.bloodAndUnitsSummary(), style = MaterialTheme.typography.bodySmall)
    Text(
        request.responseSummary(),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    request.facilitySummary()?.let {
        Text(it, style = MaterialTheme.typography.bodySmall)
    }
    request.contactStatuses.takeIf { it.isNotEmpty() }?.let { statuses ->
        Text(
            "Contacts: ${statuses.joinToString()}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RequestHistoryRepostButton(
    request: RequestHistoryItem,
    reposting: Boolean,
    onRepost: () -> Unit,
) {
    if (request.canBeReposted()) {
        OutlinedButton(
            onClick = onRepost,
            enabled = !reposting,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (reposting) "Reposting…" else "Repost request")
        }
    }
}

private fun RequestHistoryItem.isPastRequest(): Boolean =
    status in setOf(
        com.lifelink.app.domain.ActiveRequestStatus.FULFILLED,
        com.lifelink.app.domain.ActiveRequestStatus.EXPIRED,
        com.lifelink.app.domain.ActiveRequestStatus.CANCELLED,
    )

private fun RequestHistoryItem.canBeReposted(): Boolean =
    status == com.lifelink.app.domain.ActiveRequestStatus.CANCELLED ||
        status == com.lifelink.app.domain.ActiveRequestStatus.EXPIRED

private fun RequestHistoryItem.bloodAndUnitsSummary(): String {
    val blood = bloodType ?: "Request"
    val unitsSummary = units?.let { count ->
        "$count unit${if (count == 1) "" else "s"}"
    } ?: "Details unavailable"
    return "$blood · $unitsSummary"
}

private fun RequestHistoryItem.responseSummary(): String =
    "$matchesResponded donor response${if (matchesResponded == 1) "" else "s"} · " +
        "$notificationsCreated notified"

private fun RequestHistoryItem.facilitySummary(): String? =
    facilityName?.let { name ->
        area?.takeIf { it.isNotBlank() }?.let { "$name · $it" } ?: name
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RequestHistoryDetailScreen(
    request: RequestHistoryItem,
    onBack: () -> Unit,
    onOpenStatus: () -> Unit,
) {
    Scaffold(
        topBar = {
            androidx.compose.material3.TopAppBar(
                title = { Text("Request details") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(request.status.label, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(
                        if (
                            request.status in setOf(
                                com.lifelink.app.domain.ActiveRequestStatus.FULFILLED,
                                com.lifelink.app.domain.ActiveRequestStatus.EXPIRED,
                                com.lifelink.app.domain.ActiveRequestStatus.CANCELLED,
                            )
                        ) {
                            "Past request"
                        } else {
                            "Active request"
                        },
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            RequestDetailsContent(request)
            Button(onClick = onOpenStatus, modifier = Modifier.fillMaxWidth()) {
                Text("Open request status")
            }
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                Text("Back to requests")
            }
        }
    }
}

@Composable
private fun RequestDetailsContent(request: RequestHistoryItem) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(request.status.label, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        DetailRow("Request ID", request.requestId.take(16))
        request.createdAt?.takeIf { it.isNotBlank() }?.let { DetailRow("Created", it) }
        request.expiresAt?.takeIf { it.isNotBlank() }?.let { DetailRow("Response deadline", it) }
        request.bloodType?.let { DetailRow("Blood type", it) }
        request.units?.let { DetailRow("Units", "$it") }
        request.urgency?.let { DetailRow("Urgency", it) }
        request.facilityName?.let { DetailRow("Facility", it) }
        request.area?.let { DetailRow("Area", it) }
        DetailRow("Donors notified", request.notificationsCreated.toString())
        DetailRow("Responses", request.matchesResponded.toString())
        if (request.contactStatuses.isNotEmpty()) {
            DetailRow("Contact status", request.contactStatuses.joinToString())
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Displays the account dashboard with request, donor, and activity navigation actions. */
@Suppress("LongParameterList")
@Composable
private fun HomeContent(
    state: EmergencyRequestUiState,
    donorState: DonorUiState,
    role: UserRole,
    onCreate: () -> Unit,
    onActive: () -> Unit,
    updates: List<UpdateItem>,
    onRequests: () -> Unit,
    onOpenUpdate: (UpdateItem) -> Unit,
    onRefreshHistory: () -> Unit,
    onDonorAction: (DonorAction) -> Unit = {},
    onOpenDonorConversation: (String, String) -> Unit = { _, _ -> },
) {
    if (role == UserRole.DONOR) {
        DonorScreen(
            state = donorState,
            onAction = onDonorAction,
            onBack = {},
            onOpenConversation = onOpenDonorConversation,
            selectedTabKey = "HOME",
            embeddedInShell = true,
            onOpenRequests = onRequests,
        )
        return
    }
    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (maxWidth >= 840.dp) {
                Row(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(Modifier.weight(1.15f), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        RequesterHomeSection(state, onCreate, onActive, onRequests, onRefreshHistory)
                    }
                    Column(Modifier.weight(0.85f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        HomeRecentActivitySection(updates, onOpenUpdate)
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    RequesterHomeSection(state, onCreate, onActive, onRequests, onRefreshHistory)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    HomeRecentActivitySection(updates, onOpenUpdate)
                }
            }
        }
    }
}

/** Groups the request summary and the single permitted next action for requesters. */
@Composable
private fun RequesterHomeSection(
    state: EmergencyRequestUiState,
    onCreate: () -> Unit,
    onActive: () -> Unit,
    onRequests: () -> Unit,
    onRefreshHistory: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Your requests",
                Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            TextButton(onClick = onRequests) { Text("View all") }
        }
        if (state.activeRequest != null) {
            ActiveRequestSummary(state, onActive)
        } else {
            RequestHistoryStatusCard(state, onRefreshHistory)
        }
        if (state.hasActiveRequest) {
            OutlinedButton(
                onClick = onActive,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) {
                Text("Manage active request", fontWeight = FontWeight.SemiBold)
            }
            Text(
                "You can start another request after this one is completed or cancelled.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Button(
                onClick = onCreate,
                enabled = state.historyLoaded && !state.historyRefreshing && state.historyError == null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(Icons.Default.Add, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Create emergency request", fontWeight = FontWeight.SemiBold)
            }
            if (!state.historyLoaded || state.historyRefreshing || state.historyError != null) {
                Text(
                    if (!state.historyLoaded || state.historyRefreshing) {
                        "Checking request status before allowing a new request."
                    } else {
                        "Refresh your request history before starting another request."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Shows a loading, error, or empty message while request history is restored. */
@Composable
private fun RequestHistoryStatusCard(state: EmergencyRequestUiState, onRefreshHistory: () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                if (!state.historyLoaded || state.historyRefreshing) {
                    "Loading your requests…"
                } else if (state.historyError != null) {
                    "Requests unavailable"
                } else {
                    "No active request"
                },
                modifier = Modifier.semantics {
                    heading()
                    liveRegion = LiveRegionMode.Polite
                },
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                state.historyError
                    ?: if (!state.historyLoaded || state.historyRefreshing) {
                        "Checking your account for saved requests."
                    } else {
                        "Create a request to find nearby blood donors."
                    },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.historyError != null) {
                TextButton(onClick = onRefreshHistory, enabled = !state.historyRefreshing) { Text("Retry") }
            }
        }
    }
}

/** Shows the most recent activity with concise previews and clear unread status. */
@Composable
private fun HomeRecentActivitySection(updates: List<UpdateItem>, onOpenUpdate: (UpdateItem) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Recent activity",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        if (updates.isEmpty()) {
            LifeLinkEmptyState(
                icon = Icons.Default.NotificationsNone,
                title = "No updates yet",
                body = "Donor responses and request updates will appear here.",
            )
        } else {
            updates.take(3).forEach { update ->
                HomeActivityItem(update, onOpenUpdate)
            }
        }
    }
}

/** Renders one activity preview with unread status, relative time, and a clear open action. */
@Composable
private fun HomeActivityItem(update: UpdateItem, onOpenUpdate: (UpdateItem) -> Unit) {
    ListItem(
        headlineContent = {
            Text(
                update.title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (update.isRead) FontWeight.Normal else FontWeight.SemiBold,
            )
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(update.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    DateUtils.getRelativeTimeSpanString(
                        update.createdAtEpochMillis,
                        System.currentTimeMillis(),
                        DateUtils.MINUTE_IN_MILLIS,
                    ).toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = {
            if (!update.isRead) {
                Text(
                    "Unread",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        },
        leadingContent = {
            Surface(
                modifier = Modifier.size(8.dp),
                shape = CircleShape,
                color = if (update.isRead) Color.Transparent else MaterialTheme.colorScheme.primary,
            ) {}
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                onClickLabel = "Open update: ${update.title}",
                role = Role.Button,
                onClick = { onOpenUpdate(update) },
            )
            .testTag("home-update-${update.id}"),
    )
}

/** Shows the current request status and response count, or nothing when no request is loaded. */
@Composable
private fun ActiveRequestSummary(state: EmergencyRequestUiState, onOpen: () -> Unit) {
    val active = state.activeRequest ?: return
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (active.isTerminal) "Latest request" else "Active request",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                active.status.label,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "${active.matchesResponded} donor responses",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onOpen) {
                Text(if (active.isTerminal) "View request" else "View live status")
                Spacer(Modifier.width(8.dp))
                Icon(Icons.AutoMirrored.Filled.ArrowForward, null)
            }
        }
    }
}

/** Previews the requester dashboard with empty request and donor state in light and dark themes. */
@Preview(name = "Home · light", widthDp = 360, heightDp = 820, showBackground = true)
@Preview(name = "Home · dark", widthDp = 360, heightDp = 820, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun HomePreview() {
    LifeLinkTheme { HomeContent(EmergencyRequestUiState(), DonorUiState(), UserRole.REQUESTER, {}, {}, emptyList(), {}, {}, {}, {}) }
}

/** Shows introductory guidance and delegates request creation or donor navigation to the caller. */
@Composable
private fun StartContent(
    role: UserRole,
    hasActiveRequest: Boolean,
    canCreateRequest: Boolean,
    onGetStarted: () -> Unit,
    onCreateRequest: () -> Unit,
    onOpenActiveRequest: () -> Unit,
    onOpenDonor: () -> Unit,
) {
    Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(32.dp),
        ) {
            StartHeader(role)
            StartActions(
                role = role,
                hasActiveRequest = hasActiveRequest,
                canCreateRequest = canCreateRequest,
                onGetStarted = onGetStarted,
                onCreateRequest = onCreateRequest,
                onOpenActiveRequest = onOpenActiveRequest,
                onOpenDonor = onOpenDonor,
            )
        }
    }
}

/** Brand mark, headline, and supporting copy at the top of the start screen. */
@Composable
private fun StartHeader(role: UserRole) {
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier =
                Modifier
                    .size(36.dp)
                    .background(
                        brush =
                        Brush.linearGradient(
                            listOf(
                                MaterialTheme.colorScheme.primary,
                                MaterialTheme.colorScheme.tertiary,
                            ),
                        ),
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(20.dp),
                )
            }
            Text(
                "LifeLink",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            if (role == UserRole.DONOR) {
                "Set up your donor profile"
            } else {
                "Find nearby blood donors"
            },
            style = androidx.compose.material3.MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            "Use approximate locations, consent-based contact, and clear request status. " +
                "LifeLink supports coordination; hospitals and blood banks remain responsible for screening and care.",
            color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            style = androidx.compose.material3.MaterialTheme.typography.bodyLarge,
        )
    }
}

/** Primary/secondary actions and the role-specific reassurance line. */
@Composable
private fun StartActions(
    role: UserRole,
    hasActiveRequest: Boolean,
    canCreateRequest: Boolean,
    onGetStarted: () -> Unit,
    onCreateRequest: () -> Unit,
    onOpenActiveRequest: () -> Unit,
    onOpenDonor: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (role == UserRole.REQUESTER && hasActiveRequest) {
            OutlinedButton(
                onClick = onOpenActiveRequest,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("View active request") }
        } else {
            Button(
                onClick = if (role == UserRole.DONOR) onOpenDonor else onCreateRequest,
                enabled = role == UserRole.DONOR || canCreateRequest,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(
                    if (role == UserRole.DONOR) Icons.Default.Person else Icons.Default.Add,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(if (role == UserRole.DONOR) "Open donor workspace" else "Create a request")
            }
            if (role == UserRole.REQUESTER && !canCreateRequest) {
                Text(
                    "Checking your request status. You can create a request after your history loads.",
                    modifier = Modifier.fillMaxWidth(),
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                )
            }
        }
        androidx.compose.material3.OutlinedButton(onClick = onGetStarted, modifier = Modifier.fillMaxWidth()) {
            Text("Go to Home")
        }
        Text(
            if (role == UserRole.DONOR) {
                "You control your availability and profile visibility."
            } else {
                "You choose when to contact a donor after they respond."
            },
            modifier = Modifier.fillMaxWidth(),
            color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
        )
    }
}

private data class SettingsSectionBindings(
    val role: UserRole,
    val donorProfileExists: Boolean,
    val donorProfileResolved: Boolean,
    val accountEmail: String,
    val accountDisplayName: String,
    val profileSaving: Boolean,
    val profileMessage: String?,
    val onSaveProfile: (String) -> Unit,
    val onRequestEmailChange: (String, (String) -> Unit) -> Unit,
    val onChangePassword: (String, String, (String, Boolean) -> Unit) -> Unit,
    val themeMode: ThemeMode,
    val onThemeModeChange: (ThemeMode) -> Unit,
    val onRequestPasswordReset: ((String) -> Unit) -> Unit,
    val onSwitchRole: () -> Unit,
    val onBecomeDonor: () -> Unit,
    val onSignOut: () -> Unit,
)

private val settingsSections = listOf(
    SettingsSection.ACCOUNT,
    SettingsSection.NOTIFICATIONS,
    SettingsSection.PRIVACY,
    SettingsSection.THEME,
    SettingsSection.HELP,
)

/** Routes the selected settings section to account, notifications, privacy, appearance, or guidance. */
@Suppress("LongParameterList")
@Composable
private fun SettingsContent(
    role: UserRole,
    accountEmail: String,
    accountDisplayName: String,
    profileSaving: Boolean,
    profileMessage: String?,
    onSaveProfile: (String) -> Unit,
    onRequestEmailChange: (String, (String) -> Unit) -> Unit,
    onChangePassword: (String, String, (String, Boolean) -> Unit) -> Unit,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    onRequestPasswordReset: ((String) -> Unit) -> Unit,
    onSwitchRole: () -> Unit,
    onBecomeDonor: () -> Unit,
    onSignOut: () -> Unit,
    donorProfileExists: Boolean = false,
    donorProfileResolved: Boolean = false,
    expandedLayout: Boolean = false,
) {
    var section by rememberSaveable { mutableStateOf<SettingsSection?>(null) }
    val bindings = SettingsSectionBindings(
        role = role,
        donorProfileExists = donorProfileExists,
        donorProfileResolved = donorProfileResolved,
        accountEmail = accountEmail,
        accountDisplayName = accountDisplayName,
        profileSaving = profileSaving,
        profileMessage = profileMessage,
        onSaveProfile = onSaveProfile,
        onRequestEmailChange = onRequestEmailChange,
        onChangePassword = onChangePassword,
        themeMode = themeMode,
        onThemeModeChange = onThemeModeChange,
        onRequestPasswordReset = onRequestPasswordReset,
        onSwitchRole = onSwitchRole,
        onBecomeDonor = onBecomeDonor,
        onSignOut = onSignOut,
    )
    // A settings subsection is a nested destination on every window size.
    // Keep both the visible back affordance and Android system back consistent.
    BackHandler(enabled = section != null) { section = null }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        SettingsHeader(section)
        Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.Top) {
            if (expandedLayout) {
                SettingsNavigationRail(section, onSectionSelected = { section = it })
                HorizontalDivider(
                    modifier = Modifier.fillMaxHeight().width(1.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
            }
            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                SettingsSectionBody(
                    section = section,
                    expandedLayout = expandedLayout,
                    bindings = bindings,
                    onBack = { section = null },
                    onSectionSelected = { section = it },
                )
            }
        }
    }
}

@Composable
private fun SettingsHeader(section: SettingsSection?) {
    Column(
        Modifier.padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (section == null) {
            Text(
                "Manage your account, privacy, notifications, and app preferences.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SettingsNavigationRail(
    section: SettingsSection?,
    onSectionSelected: (SettingsSection) -> Unit,
) {
    NavigationRail(
        modifier = Modifier.widthIn(min = 168.dp, max = 220.dp).fillMaxHeight(),
        containerColor = MaterialTheme.colorScheme.surface,
        header = {
            Text(
                "Preferences",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        },
    ) {
        settingsSections.forEach { item ->
            NavigationRailItem(
                selected = (section ?: SettingsSection.ACCOUNT) == item,
                onClick = { onSectionSelected(item) },
                icon = { SettingsSectionIcon(item) },
                label = { Text(item.label, maxLines = 2) },
                alwaysShowLabel = true,
                modifier = Modifier.testTag("settings-${item.name}"),
            )
        }
    }
}

@Composable
private fun SettingsSectionBody(
    section: SettingsSection?,
    expandedLayout: Boolean,
    bindings: SettingsSectionBindings,
    onBack: () -> Unit,
    onSectionSelected: (SettingsSection) -> Unit,
) {
    if (!expandedLayout && section == null) {
        SettingsSectionList(onSectionSelected)
    } else {
        Column(
            Modifier
                .widthIn(max = 760.dp)
                .fillMaxWidth(),
        ) {
        if (section != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("settings-back"),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back to all settings",
                    )
                }
                Text(
                    "All settings",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clickable(onClick = onBack)
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                )
            }
        }
        SettingsSectionContent(section ?: SettingsSection.ACCOUNT, bindings)
        }
    }
}

@Composable
private fun SettingsSectionList(onSectionSelected: (SettingsSection) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
    ) {
        settingsSections.forEachIndexed { index, item ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ListItem(
                headlineContent = { Text(item.label) },
                supportingContent = {
                    Text(
                        when (item) {
                            SettingsSection.ACCOUNT -> "Profile, sign-in, and security"
                            SettingsSection.NOTIFICATIONS -> "Android notification permission and in-app activity"
                            SettingsSection.PRIVACY -> "Location sharing, safety, and legal information"
                            SettingsSection.THEME -> "Appearance preferences for this device"
                            SettingsSection.HELP -> "Using LifeLink safely and getting help"
                        },
                    )
                },
                leadingContent = { SettingsSectionIcon(item) },
                trailingContent = {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSectionSelected(item) }
                    .testTag("settings-${item.name}"),
                colors = androidx.compose.material3.ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        }
    }
}

@Composable
private fun SettingsSectionContent(section: SettingsSection, bindings: SettingsSectionBindings) {
    when (section) {
        SettingsSection.ACCOUNT -> ProfileContent(
            bindings.role,
            bindings.donorProfileExists,
            bindings.donorProfileResolved,
            bindings.accountEmail,
            bindings.accountDisplayName,
            bindings.profileSaving,
            bindings.profileMessage,
            bindings.onSaveProfile,
            bindings.onRequestEmailChange,
            bindings.onChangePassword,
            bindings.onSwitchRole,
            bindings.onBecomeDonor,
            bindings.onSignOut,
        )
        SettingsSection.NOTIFICATIONS -> NotificationSettingsContent()
        SettingsSection.PRIVACY -> PrivacySafetyContent(bindings.onRequestPasswordReset)
        SettingsSection.THEME -> ThemeContent(bindings.themeMode, bindings.onThemeModeChange)
        SettingsSection.HELP -> HelpFaqContent()
    }
}

@Composable
private fun SettingsSectionIcon(section: SettingsSection) {
    val imageVector = when (section) {
        SettingsSection.ACCOUNT -> Icons.Default.Person
        SettingsSection.NOTIFICATIONS -> Icons.Default.NotificationsNone
        SettingsSection.PRIVACY -> Icons.Default.Shield
        SettingsSection.THEME -> Icons.Default.Settings
        SettingsSection.HELP -> Icons.AutoMirrored.Filled.Assignment
    }
    Icon(imageVector, contentDescription = null)
}

/** Answers common safety, matching, notification, and account-recovery questions. */
private data class HelpFaqEntry(val question: String, val answer: String)

private val helpFaqEntries = listOf(
    HelpFaqEntry(
        "Is LifeLink an emergency service?",
        "No. Call your local emergency number for immediate medical help. " +
            "LifeLink helps coordinate requests and donor connections; " +
            "it does not replace clinicians or emergency services.",
    ),
    HelpFaqEntry(
        "How does donor location privacy work?",
        "The donor map shows approximate areas. Exact location is shared only " +
            "in an authorized, consent-based request flow.",
    ),
    HelpFaqEntry(
        "When can I message another person?",
        "Messaging is tied to an eligible request connection. Share contact details " +
            "only when you are comfortable and use the available consent action.",
    ),
    HelpFaqEntry(
        "Why did I not receive a notification?",
        "Check Android notification permission and channel settings. You can still " +
            "review durable activity in the Updates area of LifeLink.",
    ),
    HelpFaqEntry(
        "How do I recover my account?",
        "Use the password-reset action in Privacy, Safety & Legal. For further help, " +
            "use the support contact supplied by your deployment administrator.",
    ),
)

/** Answers common safety, matching, notification, and account-recovery questions. */
@Composable
private fun HelpFaqContent() {
    var expandedFaq by rememberSaveable { mutableStateOf(-1) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingsSubpageHeader("Help & FAQ", "Quick answers about using LifeLink safely.")
        helpFaqEntries.forEachIndexed { index, faq ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            HelpFaqRow(
                faq = faq,
                expanded = expandedFaq == index,
                onClick = { expandedFaq = if (expandedFaq == index) -1 else index },
            )
        }
    }
}

@Composable
private fun HelpFaqRow(
    faq: HelpFaqEntry,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 4.dp, vertical = 12.dp)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(faq.question, Modifier.weight(1f), fontWeight = FontWeight.Medium)
            Text(
                if (expanded) "−" else "+",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleMedium,
            )
        }
        if (expanded) {
            Text(
                faq.answer,
                Modifier.padding(top = 8.dp, end = 28.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** Opens Android's app-notification controls rather than storing a duplicate permission preference. */
@Composable
private fun NotificationSettingsContent() {
    val context = LocalContext.current
    val notificationManager = remember(context) { NotificationManagerCompat.from(context) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var notificationsEnabled by remember(notificationManager) {
        mutableStateOf(notificationManager.areNotificationsEnabled())
    }
    DisposableEffect(lifecycleOwner, notificationManager) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsEnabled = notificationManager.areNotificationsEnabled()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingsSubpageHeader("Notifications", "Manage device alerts and in-app activity.")
        DeviceNotificationSetting(notificationsEnabled) { openAppNotificationSettings(context) }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        InAppActivitySetting()
    }
}

@Composable
private fun DeviceNotificationSetting(enabled: Boolean, onOpenSettings: () -> Unit) {
    ListItem(
        headlineContent = { Text("Device notifications") },
        overlineContent = {
            Text(
                if (enabled) "Allowed" else "Blocked",
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        },
        supportingContent = {
            Text(
                if (enabled) {
                    "Notifications are allowed. Individual channels can still be muted in Android settings."
                } else {
                    "Notifications are blocked for LifeLink. Enable them in Android settings to receive alerts."
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = {
            TextButton(onClick = onOpenSettings, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Open")
            }
        },
        colors = androidx.compose.material3.ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    )
}

@Composable
private fun InAppActivitySetting() {
    ListItem(
        headlineContent = { Text("In-app activity") },
        supportingContent = {
            Text(
                "Activity history remains available from the notification bell, even when " +
                    "device notifications are disabled.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = androidx.compose.material3.ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    )
}

private fun openAppNotificationSettings(context: Context) {
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    } else {
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
    }
    context.startActivity(intent)
}

/** Summarizes existing privacy boundaries without implying controls the app does not yet expose here. */
@Composable
@Suppress("UnusedPrivateMember")
private fun PrivacySettingsContent() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "Privacy",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Donor locations", fontWeight = FontWeight.SemiBold)
                Text(
                    "The donor map shows approximate areas, not exact coordinates. " +
                        "Exact location sharing is request-scoped and requires donor consent.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Chat history", fontWeight = FontWeight.SemiBold)
                Text(
                    "Messages are stored on LifeLink servers and are readable by the two participants in that conversation. " +
                        "Offline message history and saved-message bookmarks are not currently available.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun PrivacySafetyContent(onRequestPasswordReset: ((String) -> Unit) -> Unit) {
    var legalDocument by remember { mutableStateOf<LegalDocument?>(null) }
    var resetMessage by rememberSaveable { mutableStateOf<String?>(null) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            "Privacy, Safety & Legal",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            "Understand what is shared and review the documents governing your use of LifeLink.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text("Privacy", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        PrivacyCapabilityCard(
            title = "Location and matching",
            status = "Approximate by default",
            body = "The map shows approximate areas. Exact location and identity details " +
                "are shared only through an authorized, consent-based request flow. " +
                "Availability does not guarantee eligibility or a successful connection.",
        )
        PrivacyCapabilityCard(
            title = "Messages and contact details",
            status = "Participant access",
            body = "Conversation messages are visible to their participants. Contact details " +
                "are shared only through the available consent action. Never send " +
                "passwords, payment details, or medical records in chat.",
        )
        PrivacyCapabilityCard(
            title = "Privacy requests",
            status = "Not available in-app",
            body = "Consent history, data export, account deletion requests, and request-status " +
                "tracking are not implemented in this build. Use the support or privacy " +
                "contact supplied by your deployment administrator.",
        )
        Text("Account security", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "If you suspect unauthorized access, reset your password and sign out of this device.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { onRequestPasswordReset { message -> resetMessage = message } },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("Send password reset link") }
                resetMessage?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
        Text("Legal documents", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Review the current policy and terms.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LegalDocumentPicker(onSelect = { legalDocument = it })
            }
        }
        Text(
            "LifeLink does not replace emergency medical services. For immediate medical help, contact your local emergency number.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    legalDocument?.let { document ->
        LegalDocumentDialog(document = document, onDismiss = { legalDocument = null })
    }
}

@Composable
private fun PrivacyCapabilityCard(title: String, status: String, body: String) {
    ListItem(
        headlineContent = { Text(title, fontWeight = FontWeight.Medium) },
        overlineContent = {
            Text(status, color = MaterialTheme.colorScheme.primary)
        },
        supportingContent = {
            Text(body, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        colors = androidx.compose.material3.ListItemDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

/** Displays accessible theme choices and reports the selected mode through [onThemeModeChange]. */
@Composable
private fun ThemeContent(themeMode: ThemeMode, onThemeModeChange: (ThemeMode) -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .selectableGroup()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingsSubpageHeader("Appearance", "Choose how LifeLink looks on this device.")
        ThemeMode.values().forEach { mode ->
            ThemeModeSetting(
                mode = mode,
                selected = themeMode == mode,
                onSelect = { onThemeModeChange(mode) },
            )
        }
    }
}

@Composable
private fun SettingsSubpageHeader(title: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            description,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun ThemeModeSetting(
    mode: ThemeMode,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val title = when (mode) {
        ThemeMode.SYSTEM -> "Use device setting"
        ThemeMode.LIGHT -> "Light"
        ThemeMode.DARK -> "Dark"
    }
    val description = when (mode) {
        ThemeMode.SYSTEM -> "Follow your Android appearance preference."
        ThemeMode.LIGHT -> "Always use a light appearance."
        ThemeMode.DARK -> "Always use a dark appearance."
    }
    ListItem(
        headlineContent = {
            Text(title, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
        },
        supportingContent = {
            Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
        colors = androidx.compose.material3.ListItemDefaults.colors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    )
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

/** Buttons that open the full privacy policy and terms documents. */
@Composable
private fun LegalDocumentPicker(onSelect: (LegalDocument) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { onSelect(PrivacyPolicyPhilippines) }, modifier = Modifier.weight(1f)) {
            Text("Privacy Policy")
        }
        OutlinedButton(onClick = { onSelect(TermsAndConditionsPhilippines) }, modifier = Modifier.weight(1f)) {
            Text("Terms and Conditions")
        }
    }
}

/**
 * Edits the account display name and exposes donor navigation and sign-out actions.
 * Requesters can opt in to donor capability after account creation.
 */
@Suppress("LongParameterList", "LongMethod")
@Composable
private fun ProfileContent(
    role: UserRole,
    donorProfileExists: Boolean,
    donorProfileResolved: Boolean,
    accountEmail: String,
    accountDisplayName: String,
    profileSaving: Boolean,
    profileMessage: String?,
    onSaveProfile: (String) -> Unit,
    onRequestEmailChange: (String, (String) -> Unit) -> Unit,
    onChangePassword: (String, String, (String, Boolean) -> Unit) -> Unit,
    onSwitchRole: () -> Unit,
    onBecomeDonor: () -> Unit,
    onSignOut: () -> Unit,
) {
    var displayName by rememberSaveable(accountDisplayName) { mutableStateOf(accountDisplayName) }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            "Account",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
            Row(
                Modifier.padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(
                    modifier = Modifier.size(48.dp),
                    shape = androidx.compose.foundation.shape.CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Default.Person,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        accountDisplayName.ifBlank {
                            accountEmail.ifBlank { "LifeLink account" }
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (accountDisplayName.isNotBlank() && accountEmail.isNotBlank()) {
                        Text(
                            accountEmail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        if (role == UserRole.DONOR) "Donor account" else "Requester account",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                if (role == UserRole.REQUESTER) "Requester details" else "Profile details",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() },
            )
            OutlinedTextField(
                value = displayName,
                onValueChange = { if (it.length <= 160) displayName = it },
                modifier = Modifier.fillMaxWidth().testTag("account-display-name"),
                label = { Text("Display name") },
                singleLine = true,
            )
            Button(
                onClick = { onSaveProfile(displayName.trim()) },
                enabled = !profileSaving && displayName.trim().length >= 2,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(if (profileSaving) "Saving…" else "Save profile") }
            profileMessage?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Sign-in & security",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() },
            )
            AccountSecurityControls(
                accountEmail = accountEmail,
                onRequestEmailChange = onRequestEmailChange,
                onChangePassword = onChangePassword,
            )
        }

        if (RoleSwitcher.shouldShowDonorCapabilityPrompt(role, donorProfileExists, donorProfileResolved)) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ListItem(
                headlineContent = { Text("Donor capability") },
                supportingContent = {
                    Text(
                        "Offer to donate as well as request blood. Your own requests are never shown as donor opportunities.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingContent = {
                    TextButton(
                        onClick = onBecomeDonor,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("open-become-donor"),
                    ) { Text("Enable") }
                },
                colors = androidx.compose.material3.ListItemDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        OutlinedButton(
            onClick = onSwitchRole,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("profile-role-switcher"),
        ) {
            Text(if (role == UserRole.DONOR) "Switch to requester mode" else "Switch to donor mode")
        }
        TextButton(
            onClick = onSignOut,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("Sign out", color = MaterialTheme.colorScheme.error) }
    }
}

/** Keeps sensitive account identity changes separate from donor operational details. */
@Composable
private fun AccountSecurityControls(
    accountEmail: String,
    onRequestEmailChange: (String, (String) -> Unit) -> Unit,
    onChangePassword: (String, String, (String, Boolean) -> Unit) -> Unit,
) {
    var accountActionMessage by rememberSaveable { mutableStateOf<String?>(null) }
    AccountEmailChangeControls(accountEmail, onRequestEmailChange)
    PhoneAndPasswordControls(onChangePassword) { message ->
        accountActionMessage = message
    }
    accountActionMessage?.let {
        Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun AccountEmailChangeControls(
    accountEmail: String,
    onRequestEmailChange: (String, (String) -> Unit) -> Unit,
) {
    var emailDraft by rememberSaveable(accountEmail) { mutableStateOf("") }
    var emailChangeSaving by remember { mutableStateOf(false) }
    var emailChangeMessage by rememberSaveable { mutableStateOf<String?>(null) }
    val normalizedEmail = emailDraft.trim()
    val emailLooksValid = android.util.Patterns.EMAIL_ADDRESS.matcher(normalizedEmail).matches()
    val emailHasInput = normalizedEmail.isNotBlank()

    HorizontalDivider()
    Text("Account email", fontWeight = FontWeight.SemiBold)
    ListItem(
        headlineContent = { Text("Current email") },
        supportingContent = {
            Text(accountEmail.ifBlank { "Not available" }, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
    )
    OutlinedTextField(
        value = emailDraft,
        onValueChange = {
            emailDraft = it.take(254)
            emailChangeMessage = null
        },
        modifier = Modifier.fillMaxWidth().testTag("account-email-field"),
        label = { Text("New email address") },
        singleLine = true,
        isError = emailHasInput && !emailLooksValid,
        supportingText = {
            if (emailHasInput && !emailLooksValid) {
                Text("Enter a valid email address.")
            }
        },
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Email,
            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
        ),
    )
    OutlinedButton(
        onClick = {
            emailChangeSaving = true
            emailChangeMessage = null
            onRequestEmailChange(normalizedEmail) { message ->
                emailChangeSaving = false
                emailChangeMessage = message
            }
        },
        enabled = !emailChangeSaving &&
            emailLooksValid &&
            normalizedEmail.lowercase() != accountEmail.trim().lowercase(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("request-email-change"),
    ) { Text(if (emailChangeSaving) "Sending confirmation…" else "Change email") }
    Text(
        "Your current email stays active until you confirm the link sent to the new address.",
        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
    emailChangeMessage?.let {
        Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Suppress("LongMethod")
@Composable
private fun PhoneAndPasswordControls(
    onChangePassword: (String, String, (String, Boolean) -> Unit) -> Unit,
    onMessage: (String) -> Unit,
) {
    var currentPassword by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var savingPassword by remember { mutableStateOf(false) }

    HorizontalDivider()
    Text("Phone number", fontWeight = FontWeight.SemiBold)
    Text(
        "Phone verification is not configured yet. " +
            "LifeLink will not save or verify a number until an SMS provider is available.",
        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag("phone-verification-unavailable"),
    )
    HorizontalDivider()
    Text("Change password", fontWeight = FontWeight.SemiBold)
    OutlinedTextField(
        value = currentPassword,
        onValueChange = { currentPassword = it },
        modifier = Modifier.fillMaxWidth().testTag("current-password-field"),
        label = { Text("Current password") },
        singleLine = true,
        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
        ),
    )
    OutlinedTextField(
        value = newPassword,
        onValueChange = { newPassword = it },
        modifier = Modifier.fillMaxWidth().testTag("new-password-field"),
        label = { Text("New password") },
        supportingText = { Text("Use at least 6 characters.") },
        singleLine = true,
        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
        ),
    )
    OutlinedTextField(
        value = confirmPassword,
        onValueChange = { confirmPassword = it },
        modifier = Modifier.fillMaxWidth().testTag("confirm-new-password-field"),
        label = { Text("Confirm new password") },
        singleLine = true,
        isError = confirmPassword.isNotEmpty() && confirmPassword != newPassword,
        supportingText = {
            if (confirmPassword.isNotEmpty() && confirmPassword != newPassword) {
                Text("Passwords do not match.")
            }
        },
        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
        ),
    )
    TextButton(
        onClick = {
            savingPassword = true
            onChangePassword(currentPassword, newPassword) { message, success ->
                savingPassword = false
                if (success) {
                    currentPassword = ""
                    newPassword = ""
                    confirmPassword = ""
                }
                onMessage(message)
            }
        },
        enabled = !savingPassword &&
            currentPassword.isNotBlank() &&
            newPassword.length >= 6 &&
            newPassword != currentPassword &&
            newPassword == confirmPassword,
        modifier = Modifier.fillMaxWidth().testTag("account-change-password"),
    ) {
        Text(if (savingPassword) "Updating password…" else "Change password")
    }
}
