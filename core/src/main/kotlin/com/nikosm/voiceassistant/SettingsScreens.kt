package com.nikosm.voiceassistant

// Deleted: the `android.*` and `androidx.activity.*` import block. Each has a named substitute —
// `Toast` to `service.notifyUser`, `Uri` to `Path`, the pickers to seam 13, the clipboard to AWT,
// the permission checks to nothing at all. `android.util.Log` is absent because this file never
// logged; it did not need the shim either way.

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import com.nikosm.voiceassistant.ui.theme.DesktopStyle
import com.nikosm.voiceassistant.ui.theme.VoiceAssistantTheme
import kotlinx.coroutines.*
import androidx.compose.foundation.gestures.scrollBy

@Composable
fun PersonaSelector(
    personaList: List<Persona>,
    currentPersona: Persona,
    onPersonaSelected: (Persona) -> Unit,
    onDismiss: () -> Unit,
    personaColor: Color,
    // Room entry point (Phase 3): listed below the personas; selecting one switches
    // the main screen into room mode. Defaults keep every existing call site working.
    rooms: List<Room> = emptyList(),
    activeRoomId: String? = null,
    onRoomSelected: ((Room) -> Unit)? = null
) {
    // M17: this was the port's one `ModalBottomSheet` — the sheet sliding up from the bottom edge
    // is a phone gesture, and it was already squared off for the desktop. It is now a small modal
    // window of its own, opened by the header's persona button or Ctrl+K, closed by its title-bar
    // button, Escape, or choosing a row. The list is unchanged.
    DialogWindow(
        onCloseRequest = onDismiss,
        title = "Select Persona",
        state = rememberDialogState(size = DpSize(460.dp, 640.dp)),
        resizable = false,
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            val scrollState = rememberScrollState()
            Column(modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(scrollState)) {
                Text("Select Persona", style = MaterialTheme.typography.titleLarge)
                Spacer(modifier = Modifier.height(16.dp))
                personaList.forEach { persona ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onPersonaSelected(persona) }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ProviderLogo(icon = persona.providerIcon, isCloud = persona.isCloud, imagePath = persona.iconImageUri)
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(persona.name, style = MaterialTheme.typography.bodyLarge, color = if (persona.name == currentPersona.name) personaColor else MaterialTheme.colorScheme.onSurface)
                    }
                }
                if (onRoomSelected != null) {
                    RoomPickerRows(
                        rooms = rooms,
                        activeRoomId = activeRoomId,
                        accentColor = personaColor,
                        onRoomSelected = onRoomSelected
                    )
                }
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

// ServerConfig/CloudApiSetting are kotlinx-serializable but not Parcelable, so the
// add/edit dialog states are persisted to instance state as JSON strings.
private val ServerConfigSaver = Saver<ServerConfig?, String>(
    save = { it?.let { config -> Json.encodeToString(ServerConfig.serializer(), config) } ?: "" },
    restore = { if (it.isEmpty()) null else runCatching { Json.decodeFromString(ServerConfig.serializer(), it) }.getOrNull() }
)

private val CloudApiSettingSaver = Saver<CloudApiSetting?, String>(
    save = { it?.let { api -> Json.encodeToString(CloudApiSetting.serializer(), api) } ?: "" },
    restore = { if (it.isEmpty()) null else runCatching { Json.decodeFromString(CloudApiSetting.serializer(), it) }.getOrNull() }
)

/**
 * The top-level Settings categories, in the order they appear on the flat list.
 *
 * Plain data rather than an enum so each entry carries its own icon AND its section caption,
 * which keeps both the grouping and the drill-down target a single registry: adding a category
 * is one line here, and it appears in the right section with no other edit. The section a
 * category belongs to is therefore NEVER written into the composable — it is derived from this
 * order by [settingsCategoryGroups].
 */
internal val SETTINGS_CATEGORIES = listOf(
    SettingsCategory("General", Icons.Default.Settings, SettingsGroup.APP),
    SettingsCategory("Servers", Icons.Default.Dns, SettingsGroup.CONNECTIONS),
    SettingsCategory("Cloud", Icons.Default.Cloud, SettingsGroup.CONNECTIONS),
    // M9. In Connections since 2026-10-18 at the user's request: an MCP server is a connection
    // to something external, like the servers and providers above it, not a persona permission.
    SettingsCategory("MCP", Icons.Default.Extension, SettingsGroup.CONNECTIONS),
    SettingsCategory("Personas", Icons.Default.Person, SettingsGroup.ASSISTANTS),
    SettingsCategory("Rooms", Icons.Default.Forum, SettingsGroup.ASSISTANTS),
    // After Personas, not beside them: a skill only means something once the persona that
    // can enable it exists, so the order follows "what to configure" rather than the alphabet.
    SettingsCategory("Skills", Icons.Default.AutoAwesome, SettingsGroup.ASSISTANTS),
    // M18.1: the other kind of persona context — a library of background entries a persona can
    // switch on. Filed beside Skills because both are authored once and referenced by id.
    SettingsCategory("Lorebooks", Icons.Default.MenuBook, SettingsGroup.ASSISTANTS),
    // Machine-level pages, filed together under System on 2026-10-18 at the user's request.
    // Audio and Health describe this machine; Filesystem, Terminal and Screen are grants to it. M2's
    // audio page still comes first because the persona editor's output picker lists the same
    // devices, and a user who has not chosen a microphone here meets that list cold.
    SettingsCategory("Audio", Icons.Default.Mic, SettingsGroup.SYSTEM),
    // M12: on-demand checks of the configured servers, so it sits beside the machine pages
    // rather than the connection definitions it tests.
    SettingsCategory("Health", Icons.Default.MonitorHeart, SettingsGroup.SYSTEM),
    // M8/M16. Filesystem first because Terminal's working directory is that folder, and the
    // two are different grants: files are contained by a path, a shell is not.
    SettingsCategory("Filesystem", Icons.Default.Folder, SettingsGroup.SYSTEM),
    SettingsCategory("Terminal", Icons.Default.Terminal, SettingsGroup.SYSTEM),
    // M19: the other screen-facing grant. It sits beside Terminal because it is equally a
    // permission to reach beyond the conversation, not a description of the machine.
    SettingsCategory("Screen", Icons.Default.Monitor, SettingsGroup.SYSTEM)
)

/**
 * The section captions. Held here rather than inline in the composable so the registry
 * stays the single place a category (or a whole section) is declared.
 */
internal enum class SettingsGroup(val caption: String) {
    APP("App"),
    CONNECTIONS("Connections"),
    ASSISTANTS("Assistants"),
    SYSTEM("System")
}

/** One entry of the flat top-level Settings list. */
internal data class SettingsCategory(
    val title: String,
    val icon: ImageVector,
    val group: SettingsGroup
)

/** One caption and the categories filed under it, in registry order. */
internal data class SettingsCategoryGroup(
    val caption: String,
    val categories: List<SettingsCategory>
)

/**
 * The categories folded into captioned sections, derived from [SETTINGS_CATEGORIES] order.
 *
 * `groupBy` returns a LinkedHashMap, so sections appear in the order their first member does —
 * reordering the registry reorders the screen, and a new category needs no other edit.
 */
internal fun settingsCategoryGroups(
    categories: List<SettingsCategory> = SETTINGS_CATEGORIES
): List<SettingsCategoryGroup> =
    categories.groupBy { it.group }
        .map { (group, members) -> SettingsCategoryGroup(group.caption, members) }

// ---------------------------------------------------------------------------------
// Row summaries
//
// Pure functions beside the composable (the `roomMemberSummary` / `roomCapSummary`
// pattern), because what each row says must be unit-testable without a device and without
// a composition. They read only what the dialog ALREADY collects — no disk access, so a
// summary can never block or slow the first frame.
// ---------------------------------------------------------------------------------

/**
 * The General screen's own contents, listed as they are today: Appearance, Data & Usage,
 * Location, Identity, History, Backup & Recovery. Static on purpose — this category has no counts
 * to report, and inventing any would rot the moment a section is added.
 */
internal const val GENERAL_SETTINGS_SUMMARY = "Appearance, identity, usage, location, history, backup"

/** "$count word", with the label pluralized at n > 1. */
internal fun countedItems(count: Int, singular: String, plural: String): String =
    "$count " + if (count == 1) singular else plural

/**
 * What the Servers row says, e.g. `2 Ollama, 1 gateway, 1 image-gen`.
 *
 * Zero segments are omitted entirely rather than shown as "0 …" — a row reading
 * "2 Ollama, 0 gateway" is noise — and a genuinely empty Servers screen says so instead.
 * "Ollama" and "image-gen" are product/kind names and stay invariant; "gateway" pluralizes.
 */
internal fun serversSummary(ollama: Int, gateway: Int, imageGen: Int): String {
    val segments = buildList {
        if (ollama > 0) add(countedItems(ollama, "Ollama", "Ollama"))
        if (gateway > 0) add(countedItems(gateway, "gateway", "gateways"))
        if (imageGen > 0) add(countedItems(imageGen, "image-gen", "image-gen"))
    }
    return segments.joinToString(", ").ifEmpty { "No servers yet" }
}

/**
 * How many cloud providers are actually usable.
 *
 * "Set up" deliberately means [builtInWithKey] — the BUILT-IN providers are always present in
 * the list (the app seeds `DEFAULT_CLOUD_APIS` on first run whether or not the user has a key),
 * so counting the list itself would report "5 configured" on a device that has never used a
 * cloud model. Every CUSTOM provider counts: adding one is already a deliberate act, and
 * OpenAI-compatible endpoints are legitimately keyless.
 */
internal fun cloudSummary(builtInWithKey: Int, custom: Int): String {
    val total = builtInWithKey + custom
    return if (total == 0) "None set up yet" else countedItems(total, "provider", "providers")
}

internal fun personasSummary(count: Int): String =
    if (count == 0) "No personas yet" else countedItems(count, "persona", "personas")

internal fun roomsSummary(count: Int): String =
    if (count == 0) "No rooms yet" else countedItems(count, "room", "rooms")

internal fun skillsSummary(count: Int): String =
    if (count == 0) "No skills yet" else countedItems(count, "skill", "skills")

/**
 * Every category's summary line, keyed by the category itself.
 *
 * Built once per state change and handed to the list, so the composable only renders and a
 * test can assert the whole set without composing anything. Derived from the registry, so a
 * new category is covered by adding its summary case here — no silent blank row.
 */
internal fun settingsCategorySummaries(
    ollamaServers: Int,
    gatewayServers: Int,
    imageGenServers: Int,
    cloudProvidersWithKey: Int,
    customCloudProviders: Int,
    personas: Int,
    rooms: Int,
    skills: Int
): Map<SettingsCategory, String> = buildMap {
    SETTINGS_CATEGORIES.forEach { category ->
        put(
            category,
            when (category.title) {
                "General" -> GENERAL_SETTINGS_SUMMARY
                "Servers" -> serversSummary(ollamaServers, gatewayServers, imageGenServers)
                "Cloud" -> cloudSummary(cloudProvidersWithKey, customCloudProviders)
                // Static: which microphone is chosen is a device id, and the row is a summary
                // rather than a status line. Naming the device here would mean enumerating the
                // audio graph to draw a settings list.
                "Audio" -> "Which microphone the assistant listens to"
                "Health" -> HEALTH_SETTINGS_SUMMARY
                "Personas" -> personasSummary(personas)
                "Rooms" -> roomsSummary(rooms)
                "Skills" -> skillsSummary(skills)
                "Lorebooks" -> LOREBOOK_SETTINGS_SUMMARY
                "Filesystem" -> FS_SETTINGS_SUMMARY
                "Terminal" -> COMMAND_SETTINGS_SUMMARY
                "Screen" -> SCREEN_SETTINGS_SUMMARY
                "MCP" -> MCP_SETTINGS_SUMMARY
                else -> ""
            }
        )
    }
}

/**
 * The flat top-level Settings list: a captioned "Settings" title, then one card per category
 * showing its title and a live one-line summary.
 *
 * Purely presentational. Tapping a row still navigates to that category's screen, and the
 * list stays inside the dialog's existing AnimatedContent slot — the drill-down, the crossfade
 * and the BackHandler are untouched.
 *
 * @param summaries precomputed per-category lines (see [settingsCategorySummaries]); passed in
 *   rather than collected here so this composable renders only what it is given, which is also
 *   what makes it testable on its own.
 */
@Composable
internal fun SettingsCategoryList(
    accentColor: Color,
    summaries: Map<SettingsCategory, String>,
    onCategorySelected: (SettingsCategory) -> Unit,
    /**
     * M17, two-pane Settings: the category whose page the right-hand pane is showing. Null for
     * the one-pane drill-down, where no row is "current" because the list itself is the screen.
     */
    activeTitle: String? = null,
    /**
     * Opens a URL from the About section; null in a host with no browser opener, where the address
     * is still shown as plain text.
     */
    onOpenUrl: ((String) -> Unit)? = null,
) {
    LazyColumn(
        // fillMaxSize, not weight(): AnimatedContent already carries the weight(1f) that
        // reserves this area, and its content lambda is not a ColumnScope.
        //
        // The insets: this dialog is a fullscreen, edge-to-edge window, so the list used to
        // start underneath the status bar. statusBarsPadding plus the display cutout's
        // horizontal edges keeps the title clear of both, and degrades to no padding on a
        // window that reports none.
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 12.dp)
    ) {
        item(key = "settings-title") {
            Text(
                text = "Settings",
                fontSize = 24.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 8.dp, bottom = 8.dp)
            )
        }

        settingsCategoryGroups().forEach { group ->
            item(key = "settings-caption-${group.caption}") {
                Text(
                    text = group.caption,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)
                )
            }
            items(group.categories, key = { it.title }) { category ->
                SettingsCategoryRow(
                    category = category,
                    summary = summaries[category].orEmpty(),
                    accentColor = accentColor,
                    selected = category.title == activeTitle,
                    onClick = { onCategorySelected(category) },
                    modifier = Modifier.padding(bottom = 6.dp)
                )
            }
        }

        // M17 follow-up: the About section at the very bottom of the Settings list (and of the
        // category rail in the two-pane layout). Rendered from the same values as the About
        // window, so the two cannot drift.
        item(key = "settings-about") {
            SettingsAboutSection(accentColor = accentColor, onOpenUrl = onOpenUrl)
        }
    }
}

/**
 * One category row: a tonal card holding an accent-tinted icon tile, the category name, a
 * one-line summary and the chevron.
 *
 * Sizing is deliberately NOT fixed. The row carries a 48dp MINIMUM height (the accessibility
 * floor for a touch target, which the 12dp padding plus the 36dp tile already exceeds) and
 * lets the text grow the card at large font scales rather than clipping it — that growth is
 * also what keeps this scrollable list honest on a small screen.
 */
@Composable
private fun SettingsCategoryRow(
    category: SettingsCategory,
    summary: String,
    accentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** M17: the rail's current page (two-pane Settings only); see [SettingsCategoryList]. */
    selected: Boolean = false,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            // One node for the whole row: TalkBack reads "Servers, 2 Ollama, 1 gateway"
            // instead of walking three unlabeled pieces. The icon and chevron are decorative
            // (contentDescription = null below), so nothing extra merges in.
            .semantics(mergeDescendants = true) {
                contentDescription =
                    if (summary.isBlank()) category.title else "${category.title}, $summary"
            }
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        // The same container the existing settings cards use (SettingsSection), not a new
        // color: tonal fill, and borderless — the outline is what made this read as a form.
        // The current page's row carries the persona accent instead, which is how the rail
        // says where you are without a second selection control.
        color = if (selected) accentColor.copy(alpha = 0.18f) else Color.Black.copy(alpha = 0.2f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = accentColor.copy(alpha = 0.16f),
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = category.icon,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = category.title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (summary.isNotBlank()) {
                    Text(
                        text = summary,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
/**
 * Footer caption size, in sp. Was 12sp, the same as Close.
 *
 * Named because it is deliberately the one Settings text size that is NOT shared with
 * the rest of the chrome: the caption is a passive note rather than something to read,
 * so it sits below the group captions (13sp) instead of matching Close (12sp). It is
 * the only text that may use it — every other Settings text keeps its own size.
 */
internal val SettingsFooterCaptionSize = 10.sp

/**
 * The Settings footer's single shared copy: "Settings are automatically saved." at the
 * far left, Close at the far right, on ONE row.
 *
 * The dialog renders this exactly once, below the crossfading content, so it is pinned
 * under the scrolling category list and under every category screen without any of them
 * having to draw their own footer — there is no second copy to keep in step.
 *
 * Position only: Close keeps its accent colour and medium weight, and no other Settings
 * text size changes.
 *
 * Sizing is deliberately asymmetric. The caption takes the slack (weight 1f) and wraps
 * onto a second line at large font scales rather than being clipped; Close is measured at
 * its natural width with maxLines = 1 and softWrap = false, and carries an explicit 48dp
 * minimum height, so a wrapping caption can never squeeze it, wrap it or shrink it below
 * the accessibility floor for a touch target.
 */
@Composable
private fun SettingsFooter(
    accentColor: Color,
    onDismiss: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Settings are automatically saved.",
            fontSize = SettingsFooterCaptionSize,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.weight(1f)
        )
        TextButton(
            onClick = onDismiss,
            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
        ) {
            Text(
                text = "Close",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = accentColor,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/**
 * A category's own full screen: a header (back arrow + category name) over that
 * category's settings.
 *
 * Replaces the accordion entirely. There is no height cap and no internal scrollbox —
 * the LazyColumn here is the only thing that scrolls, exactly like the Personas/Rooms
 * list-then-editor screens already did. PersonaEditor and RoomEditor are plain Columns
 * for the same reason: no nested scroller for them to cap.
 *
 * @param onBack invoked by the header arrow; the caller clears its active-category state
 *   and the flat list reappears exactly as it was left.
 */
@Composable
private fun SettingsCategoryScreen(
    category: SettingsCategory,
    accentColor: Color,
    onBack: () -> Unit,
    /**
     * M17, two-pane Settings: the category rail is always visible, so there is nothing to go
     * back to and the arrow would point at a screen that is already beside the content.
     */
    showBack: Boolean = true,
    content: @Composable () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 20.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showBack) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back to Settings",
                        tint = accentColor
                    )
                }
                Spacer(Modifier.width(4.dp))
            } else {
                Spacer(Modifier.width(16.dp))
            }
            Text(
                text = category.title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = accentColor
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))

        // **Every category page is hosted inside a lazy item, and a lazy item is measured with
        // unbounded height.** So a page's content must not bring a scroller of its own: a
        // `verticalScroll` here is measured against infinity and Compose throws
        // "Vertically scrollable component was measured with an infinity maximum height
        // constraints", which kills the window on opening that page. M8's Filesystem page did
        // exactly that and crashed every time it was opened; `SettingsCategoriesTest` pins the rule
        // so the next page cannot, and `ModelPicker` states it one host up.
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 4.dp)
        ) {
            item(key = "category-${category.title}") {
                content()
            }
        }
    }
}

/**
 * Which row of the Personas list a shortcut target names.
 *
 * The header icon does not carry an index — it carries a NAME, because that is all the chat
 * header has (it knows `currentPersona`, not the list's ordering, which the user can change
 * with the reordering arrows). Persona names are unique, so the name resolves to exactly one
 * row.
 *
 * Pure and separate from the composable for the same reason as the row-summary helpers: what
 * the shortcut does is unit-testable without a device, without a composition and without a
 * service. Returns null when the persona is gone — the caller then does NOTHING at all rather
 * than opening the list or, worse, landing the editor on whichever persona shifted into that
 * slot.
 */
internal fun personaEditorIndex(personas: List<Persona>, name: String?): Int? {
    if (name.isNullOrBlank()) return null
    val index = personas.indexOfFirst { it.name == name }
    return if (index >= 0) index else null
}

/** M17: the width at which Settings replaces the drill-down with the two-pane desktop shape. */
private val SETTINGS_TWO_PANE_MIN_WIDTH = 840.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsDialog(
    service: AssistantService?,
    onDismiss: () -> Unit,
    personaColor: Color,
    /**
     * Name of the persona whose editor should already be open when this dialog appears — the
     * chat header's persona icon. One-shot: consumed via [onOpenPersonaEditorConsumed] and
     * never re-read, so a rotation cannot reopen the editor behind the user's back.
     */
    openPersonaEditorFor: String? = null,
    onOpenPersonaEditorConsumed: () -> Unit = {},
    /**
     * M17: render the content WITHOUT the AlertDialog wrapper, for the desktop's own Settings
     * window. An AlertDialog inside a desktop `Window` would open a second, modal OS window on
     * top of a window that is already the settings surface; the desktop hosts the content
     * directly instead. Defaulted, so every existing call site and UI test is untouched.
     */
    embedded: Boolean = false,
    /**
     * Opens a URL from the About section. Null in a host with no browser opener, where the
     * addresses are shown as plain text; the desktop Settings window passes its opener.
     */
    onOpenUrl: ((String) -> Unit)? = null,
) {
    // Drill-down navigation, one level above the Personas/Rooms list-then-editor pattern:
    // which category screen is showing, null = the flat top-level list.
    //
    // Ephemeral by design: a plain `remember` (not `rememberSaveable`, nothing written to
    // SettingsManager) so Settings always opens on the flat list, and no navigation state
    // is persisted across app restarts.
    var activeCategory by remember { mutableStateOf<SettingsCategory?>(null) }
    // "This dialog was opened by the chat header's persona icon", as the persona it targets.
    // `rememberSaveable` because it is the one piece of this dialog's state that a rotation
    // MUST keep: it is what makes leaving return to the chat rather than strand the user on the
    // flat Settings list. The OPEN REQUEST itself stays ephemeral — see [editRequestDone].
    var shortcutPersonaName by rememberSaveable { mutableStateOf<String?>(null) }
    // One-shot latch for the open request. Plain `remember` on purpose, for the same reason the
    // request is: it must not outlive the composition, or a rotation re-opens the editor.
    var editRequestDone by remember { mutableStateOf(false) }
    var pendingEditIndex by remember { mutableStateOf<Int?>(null) }

    var totalCost by remember { mutableDoubleStateOf(0.0) }
    var serverBases by remember { mutableStateOf<List<ServerConfig>>(emptyList()) }
    var ollamaBases by remember { mutableStateOf<List<ServerConfig>>(emptyList()) }
    // Whether the Ollama list has been DELIVERED at least once. An empty list means two very
    // different things — "the collector has not run yet" (the first frame of every composition,
    // and what a `rememberSaveable` models-screen selection sees after a rotation) versus "the
    // list loaded and really is empty" (the last server was deleted) — and only the second may
    // clear the selection. Tracking delivery is what tells them apart.
    var ollamaLoaded by remember { mutableStateOf(false) }
    var imageGenBases by remember { mutableStateOf<List<ServerConfig>>(emptyList()) }
    var cloudApis by remember { mutableStateOf<List<CloudApiSetting>>(emptyList()) }
    // The Cloud row's summary counts custom providers too, and they live in their own flow.
    // Still no disk access: both are StateFlows the service already keeps in memory.
    var customCloudApis by remember { mutableStateOf<List<CloudApiSetting>>(emptyList()) }
    var personas by remember { mutableStateOf<List<Persona>>(emptyList()) }
    var rooms by remember { mutableStateOf<List<Room>>(emptyList()) }
    var skills by remember { mutableStateOf<List<Skill>>(emptyList()) }
    var scheduledSkills by remember { mutableStateOf<List<ScheduledSkill>>(emptyList()) }

    LaunchedEffect(service) {
        if (service != null) {
            launch { service.totalCost.collect { totalCost = it } }
            launch { service.serverBases.collect { serverBases = it } }
            launch { service.ollamaBaseUrls.collect { ollamaBases = it; ollamaLoaded = true } }
            launch { service.imageGenBases.collect { imageGenBases = it } }
            launch { service.cloudApis.collect { cloudApis = it } }
            launch { service.customCloudApis.collect { customCloudApis = it } }
            launch { service.personas.collect { personas = it } }
            launch { service.rooms.collect { rooms = it } }
            launch { service.skills.collect { skills = it } }
            launch { service.scheduledSkills.collect { scheduledSkills = it } }
        }
    }

    if (service == null) return

    val svc = service

    val personasCategory = remember { SETTINGS_CATEGORIES.first { it.title == "Personas" } }

    // The header-icon shortcut, resolved ONCE.
    //
    // Keyed on the persona list as well as the request, because `personas` starts empty and
    // fills from the service's flow a frame or two later — resolving on the first composition
    // would find nothing and (had the latch not been there) silently do nothing forever.
    // The `editRequestDone` latch is what makes "keyed on personas" safe: the second pass
    // cannot re-resolve.
    //
    // A persona that has been deleted consumes the request and does nothing, exactly like
    // `applySpontaneousDeepLink`'s rule: leaving it pending would ambush the NEXT tap.
    LaunchedEffect(openPersonaEditorFor, personas, editRequestDone) {
        if (editRequestDone) return@LaunchedEffect
        val name = openPersonaEditorFor ?: return@LaunchedEffect
        if (personas.isEmpty()) return@LaunchedEffect
        val index = personaEditorIndex(personas, name)
        editRequestDone = true
        onOpenPersonaEditorConsumed()
        if (index == null) return@LaunchedEffect
        activeCategory = personasCategory
        shortcutPersonaName = name
        pendingEditIndex = index
    }

    // `activeCategory` is deliberately ephemeral (see above), so after a rotation it is a
    // fresh null. A dialog opened by the shortcut restores its category from the SAVED flag
    // instead — that is what keeps the editor on screen across the rotation instead of
    // dropping the user back on the flat list. A dialog opened the normal way has no flag and
    // behaves exactly as it always has.
    val shownCategory = activeCategory ?: shortcutPersonaName?.let { personasCategory }

    // Leaving a shortcut-opened dialog returns to the CHAT: the user came from the chat to
    // edit one persona, so "back" means back, not "here is the whole Settings list". Opened
    // the normal way, back still pops one level and then closes, exactly as today.
    val leaveCategory: () -> Unit = {
        if (shortcutPersonaName != null) onDismiss() else activeCategory = null
    }

    // Every category row's second line, computed from what is already collected above. This is
    // derived state, so it is computed once per change and passed down: the list composable
    // renders it and reads nothing itself.
    val categorySummaries = settingsCategorySummaries(
        ollamaServers = ollamaBases.size,
        gatewayServers = serverBases.size,
        imageGenServers = imageGenBases.size,
        // A built-in provider counts as "set up" only once it carries a key — the built-ins
        // are seeded whether or not the user has one.
        cloudProvidersWithKey = cloudApis.count { it.apiKey.isNotBlank() },
        customCloudProviders = customCloudApis.size,
        personas = personas.size,
        rooms = rooms.size,
        skills = skills.size
    )

    // One `when` for every category's page, shared by the one-pane drill-down and the two-pane
    // layout below. Extracted rather than duplicated: the content must not depend on which
    // navigation shape happens to be hosting it.
    val categoryContent: @Composable (SettingsCategory) -> Unit = { category ->
        when (category.title) {
            "General" -> GeneralSettings(
                service = svc,
                totalCost = totalCost,
                onDismiss = onDismiss
            )
            "Audio" -> AudioSettings(service = svc)
            "Health" -> ServerHealthSettings(service = svc)
            "Lorebooks" -> LorebookSettings(service = svc)
            "Filesystem" -> FsToolSettings(service = svc)
            "Terminal" -> CommandSettings(service = svc)
            "Screen" -> ScreenSettings(service = svc)
            "MCP" -> McpSettings(service = svc)
            "Servers" -> ServerSettings(
                service = svc,
                gateways = serverBases,
                ollama = ollamaBases,
                ollamaLoaded = ollamaLoaded,
                imageGen = imageGenBases,
                currentThemeColor = personaColor
            )
            "Cloud" -> CloudSettings(
                service = svc,
                apis = cloudApis
            )
            "Personas" -> PersonaSettings(
                service = svc,
                personas = personas,
                currentThemeColor = personaColor,
                initialEditingIndex = pendingEditIndex,
                onInitialEditConsumed = { pendingEditIndex = null }
            )
            "Rooms" -> RoomSettings(
                service = svc,
                rooms = rooms,
                personas = personas,
                currentThemeColor = personaColor
            )
            // One `when` branch, as the M1 marker said, and the reasoning it
            // recorded travels with the arguments: personas are passed so each
            // row can say who would lose a shared skill on delete.
            "Skills" -> SkillSettings(
                service = svc,
                skills = skills,
                personas = personas,
                currentThemeColor = personaColor,
                scheduledSkills = scheduledSkills
            )
        }
    }

    // The content is a value rather than an inline block so the desktop can host it in an
    // application Window (embedded = true) without the dialog wrapper. The wrapper below keeps
    // the Android-shaped presentation for every other caller.
    val content: @Composable () -> Unit = {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = androidx.compose.ui.graphics.RectangleShape,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                // M17: the desktop shape. A wide window keeps the category list visible as a
                // rail on the left and puts the page beside it; the narrow path below is the
                // ported drill-down, unchanged, for the same window when it is narrowed (and
                // for every phone-shaped host and UI test).
                if (maxWidth >= SETTINGS_TWO_PANE_MIN_WIDTH) {
                    // The first category is the default page, but the state is NOT written:
                    // `activeCategory` stays ephemeral, so opening Settings always lands on
                    // General and a rotation behaves as it always has.
                    val railCategory = shownCategory ?: SETTINGS_CATEGORIES.first()
                    Row(modifier = Modifier.fillMaxSize()) {
                        Surface(
                            modifier = Modifier.width(340.dp).fillMaxHeight(),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.18f)
                        ) {
                            SettingsCategoryList(
                                accentColor = personaColor,
                                summaries = categorySummaries,
                                activeTitle = railCategory.title,
                                onCategorySelected = { activeCategory = it },
                                onOpenUrl = onOpenUrl,
                            )
                        }
                        VerticalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                        )
                        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            SettingsCategoryScreen(
                                category = railCategory,
                                accentColor = personaColor,
                                onBack = {},
                                showBack = false
                            ) {
                                categoryContent(railCategory)
                            }
                            SettingsFooter(accentColor = personaColor, onDismiss = onDismiss)
                        }
                    }
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        // System back/gesture: leave the category screen before dismissing
                        // Settings, matching the header arrow. On the flat list it falls
                        // through to the dialog's own onDismissRequest. A shortcut-opened
                        // dialog leaves all the way out (see leaveCategory), so back from the
                        // editor lands on the chat.
                        // Deleted: `BackHandler(enabled = shownCategory != null) { leaveCategory() }`,
                        // the system back gesture. A desktop window has no back button, and the
                        // header arrow the comment above refers to is the affordance that
                        // remains — which is also what upstream's own comment called the
                        // equivalent ("matching the header arrow"). The Escape key would be the
                        // natural desktop addition and is M3's, with the rest of the settings
                        // navigation.

                        // Crossfade between the flat list and the active category screen.
                        // Replaces the accordion's expand/shrink: exactly one of the two is
                        // ever on screen.
                        AnimatedContent(
                            targetState = shownCategory,
                            transitionSpec = {
                                fadeIn(animationSpec = tween(220)) togetherWith
                                    fadeOut(animationSpec = tween(150))
                            },
                            modifier = Modifier.weight(1f),
                            label = "settingsCategoryNav"
                        ) { category ->
                            if (category == null) {
                                SettingsCategoryList(
                                    accentColor = personaColor,
                                    summaries = categorySummaries,
                                    onCategorySelected = { activeCategory = it },
                                    onOpenUrl = onOpenUrl,
                                )
                            } else {
                                SettingsCategoryScreen(
                                    category = category,
                                    accentColor = personaColor,
                                    onBack = leaveCategory
                                ) {
                                    categoryContent(category)
                                }
                            }
                        }

                        // One footer for the whole dialog, so it is pinned below the scrolling
                        // content on the category list AND on every category screen. Same close
                        // affordance as before, now a single caption/Close row.
                        SettingsFooter(accentColor = personaColor, onDismiss = onDismiss)
                    }
                }
            }
        }
    }
    if (embedded) {
        content()
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            // Fullscreen settings: fill the whole screen (the previous 90%-height
            // window with 16dp gutters wasted space on dense tabs like Servers).
            // Scoped to the dialog only — the system back gesture/button still
            // dismisses via onDismissRequest.
            modifier = Modifier.fillMaxSize(),
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            content()
        }
    }
}

// DROPPED, NOT DEFERRED — PLAN.md §9's substitution table, and this comment is the record.
//
// Upstream's `QuickSettingsTileRow()` drew "Add Celeste to your Quick Settings panel" and a button
// calling `StatusBarManager.requestAddTileService(ComponentName(context, CelesteTileService::class
// .java), …)` — an Android panel the user has to pin the tile into by hand, and an API that only
// exists from API 33 up. §9 names its equivalent instead of a resurrection: **the tray**, which M4
// built, and which carries the same one-tap voice entry (`Listen now`, and `--listen` behind a
// compositor binding) without asking anyone to pin anything.
//
// So there is no `QuickSettingsTileRow` to restore and no marker left here: the feature exists, on
// the surface this platform has for it. What a user needs from this screen is where that surface is,
// and the "Shortcuts" section below says so.



/**
 * What "Exclude credentials" removes from an exported backup. Every claim here is checked against
 * [redactBackupCredentials] in BackupRedaction.kt — keep the two in step.
 */
internal const val EXCLUDE_CREDENTIALS_DESCRIPTION =
    "Cleared: passwords and API keys for servers, image generators, cloud providers and RAG; " +
    "the RAG username; MCP environment values and headers; user:password, query strings and " +
    "fragments in URLs; and the value after flags such as --token, --api-key, --apikey, --key, " +
    "--password, --secret, --auth and --bearer in MCP arguments. Kept: server usernames, the " +
    "rest of each URL, all chats — main, room and persona — exactly as written, personas, rooms, " +
    "skills, persona artwork, message images, schedules and location. Text typed into a chat or " +
    "persona prompt is not screened, and a secret passed as a bare argument cannot be detected, " +
    "so both stay in the file."

/**
 * General category screen: appearance, chat font, cost, location, history, backup.
 *
 * Body of [SettingsCategoryScreen] — a whole category's content, not an embeddable
 * block. There is no wrapper surface and no expand state here: the screen header and the
 * page scroll are provided by the category screen, and this is just the form.
 */
@Composable
fun GeneralSettings(
    service: AssistantService,
    totalCost: Double,
    onDismiss: () -> Unit
) {

    // Celestial UI toggle state (collected from the service so the switch
    // reflects the live value and flips reactively when changed).
    var celestialUi by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        service.celestialUi.collect { celestialUi = it }
    }

    // Dark theme: the application's own choice, default ON (see AssistantService.darkTheme).
    var darkTheme by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        service.darkTheme.collect { darkTheme = it }
    }

    // M17 follow-up (2026-10-18): Celeste's palette or the desktop's current GTK theme.
    var desktopStyle by remember { mutableStateOf(DesktopStyle.CELESTE) }
    LaunchedEffect(Unit) {
        service.desktopStyle.collect { desktopStyle = it }
    }

    // M14: reply notifications when the window is elsewhere.
    var notifyReplies by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        service.notifyRepliesWhenUnfocused.collect { notifyReplies = it }
    }

    var chatFontSize by remember { mutableStateOf(14f) }
    LaunchedEffect(Unit) {
        service.chatFontSize.collect { chatFontSize = it }
    }

    // Fix #7: optional password encryption for exported backups. The password is
    // collected HERE (checkbox + fields + validation below), but the actual
    // encryption/decryption runs service-side on serviceScope — see
    // exportBackupToFile/importBackupFromFile — so it stays dialog-closure-safe.
    var encryptExport by remember { mutableStateOf(false) }
    var exportPassword by remember { mutableStateOf("") }
    var exportConfirmPassword by remember { mutableStateOf("") }
    var exportPasswordError by remember { mutableStateOf<String?>(null) }
    var pendingExportPassword by remember { mutableStateOf<String?>(null) }
    // Redact credentials from the exported file. A plain-text export that would still carry them
    // asks first (showExportConfirmation); the answer is decided by decideExport in ExportDecision.kt.
    var excludeCredentials by remember { mutableStateOf(false) }
    var showExportConfirmation by remember { mutableStateOf(false) }

    // Upstream used `ActivityResultContracts.CreateDocument("application/json")` and
    // `ActivityResultContracts.OpenDocument()` here. Seam 13 replaces both, and the two
    // launchers become calls because the desktop dialog answers immediately.
    //
    // One thing upstream did deliberately is gone with them: the import picker passed a single
    // `"*/*"` type "because some OEM pickers (MIUI) fail to match real files when a multi-type
    // list is passed, hiding existing backups". That was a fact about MIUI's picker, not about
    // backups; an AWT dialog has no type list to get wrong. The service still validates the
    // format and still reports "Invalid format" for a wrong file, which is the guarantee that
    // mattered.
    fun exportBackup(exclude: Boolean) {
        val target = runCatching {
            service.fileDialogs.save("celeste-backup.json", "Export backup")
        }.getOrNull() ?: return
        // Runs on serviceScope (inside the service) so closing the Settings dialog can
        // no longer cancel the export mid-write and leave a truncated file.
        service.exportBackupToFile(target, pendingExportPassword, exclude)
        pendingExportPassword = null
    }

    fun importBackup() {
        val source = runCatching {
            service.fileDialogs.openTextFile("Import backup")
        }.getOrNull() ?: return
        // Runs on serviceScope (inside the service) so closing the Settings dialog can
        // no longer cancel a half-applied import. Encrypted backups pause that coroutine
        // on a password prompt (backupPasswordRequested below).
        service.importBackupFromFile(source)
    }

    var showImportPasswordDialog by remember { mutableStateOf(false) }
    var importPassword by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        service.backupPasswordRequested.collect { requested ->
            showImportPasswordDialog = requested
            if (requested) importPassword = ""
        }
    }

Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
    SettingsSectionHeader(title = "Appearance", icon = Icons.Default.Palette)
    SettingsSection {
        // M17 follow-up (2026-10-18): which palette the whole application paints with. Celeste is
        // the app's own scheme; GTK follows the desktop's current theme (Arc-Dark on the
        // development machine), read at launch and in the language of the desktop the window sits
        // in. Kept as two plain radio rows rather than a slider: there are exactly two answers.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Desktop style", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Celeste keeps the app's own palette. GTK uses the colours of the current " +
                        "GTK theme; a theme changed while the app is open applies at the next launch.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = desktopStyle == DesktopStyle.CELESTE,
                onClick = { service.setDesktopStyle(DesktopStyle.CELESTE) }
            )
            Text("Celeste", style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.width(24.dp))
            RadioButton(
                selected = desktopStyle == DesktopStyle.GTK,
                onClick = { service.setDesktopStyle(DesktopStyle.GTK) }
            )
            Text("GTK (current theme)", style = MaterialTheme.typography.bodyLarge)
        }
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 12.dp),
            color = Color.White.copy(alpha = 0.05f)
        )
        // Dark theme: the application's own scheme, not the desktop's. It defaults ON because
        // the desktop's preference cannot be read here (see AssistantService.darkTheme), and it
        // repaints the whole window the moment it flips — the root theme collects the flow.
        // In GTK style the desktop's theme decides, so the switch applies to Celeste only.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Dark theme", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (desktopStyle == DesktopStyle.GTK) {
                        "Applies to the Celeste style. In GTK style the desktop's theme decides."
                    } else {
                        "Celeste's dark colours. Off switches the whole window to the light scheme."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
            Switch(
                checked = darkTheme,
                onCheckedChange = { service.setDarkTheme(it) },
                enabled = desktopStyle == DesktopStyle.CELESTE
            )
        }
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 12.dp),
            color = Color.White.copy(alpha = 0.05f)
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Celestial UI (beta)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Starfield + planet voice screen with HUD transcript. " +
                        "Text mode keeps the classic layout. Toggle back anytime.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
            Switch(
                checked = celestialUi,
                onCheckedChange = { service.setCelestialUi(it) }
            )
        }
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 12.dp),
            color = Color.White.copy(alpha = 0.05f)
        )
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Chat Font Size", style = MaterialTheme.typography.titleMedium)
                Text("${chatFontSize.toInt()} sp", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = chatFontSize,
                onValueChange = { service.setChatFontSize(it) },
                valueRange = 12f..24f,
                steps = 11, // 12, 13, ..., 24 -> 13 values, 12 gaps -> 11 steps
                modifier = Modifier.fillMaxWidth()
            )
            // Live preview
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f), RoundedCornerShape(8.dp))
                    .padding(12.dp)
            ) {
                Text(
                    "Sample message at ${chatFontSize.toInt()}sp size.",
                    fontSize = chatFontSize.sp,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
                )
            }
        }
    }

    // M18.4: what a persona's `{{user}}` resolves to. Saved on every keystroke like "Assistant
    // Location" below — the settings store is a key-value file and a lost keystroke is worse than
    // a few small writes. Blank means the placeholder falls back to the literal word "user".
    var userNickname by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        userNickname = service.settingsManager.getUserNickname()
    }
    SettingsSectionHeader(title = "Identity", icon = Icons.Default.Person)
    SettingsSection {
        OutlinedTextField(
            value = userNickname,
            onValueChange = {
                userNickname = it
                service.settingsManager.saveUserNickname(it)
            },
            label = { Text("Your name") },
            supportingText = {
                Text(
                    "Persona prompts, skills and lorebooks can use placeholders: {{user}} becomes " +
                        "this name, alongside {{cur_date}}, {{cur_time}}, {{timezone}}, " +
                        "{{model_name}}, {{char}} and {{location}}. An unknown placeholder is left " +
                        "as written."
                )
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
    }

    // The window's size, remembered across launches (2026-10-17, by request). A switch rather than
    // something automatic, because the failure mode of remembering is silent and annoying — an app
    // that reopens at a size chosen by accident, on a screen that is no longer attached — and a person
    // should be able to turn that off without editing a settings file.
    var rememberWindowSize by remember { mutableStateOf(service.settingsManager.getRememberWindowSize()) }
    SettingsSectionHeader(title = "Notifications", icon = Icons.Default.Notifications)
    SettingsSection {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Reply notifications", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Notify when a reply arrives while the window is in the background. A notification " +
                        "disappears when you come back, and silent mode still wins.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
            Switch(
                checked = notifyReplies,
                onCheckedChange = { service.setNotifyRepliesWhenUnfocused(it) }
            )
        }
    }

    SettingsSectionHeader(title = "Window", icon = Icons.Default.OpenInFull)
    SettingsSection {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Remember window size", style = MaterialTheme.typography.titleMedium)
                Text(
                    "The window reopens at the size you left it. Off means it always starts at the " +
                        "default. Moving it is never remembered.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                )
            }
            Switch(
                checked = rememberWindowSize,
                onCheckedChange = {
                    rememberWindowSize = it
                    service.settingsManager.saveRememberWindowSize(it)
                },
            )
        }
    }

    // M20 follow-up: weather in the Live HUD. Off by default and backed by an MCP server the user
    // already configured — the HUD never opens a server it was not pointed at.
    var weatherInHud by remember { mutableStateOf(service.settingsManager.isWeatherInHudEnabled()) }
    var weatherServerId by remember { mutableStateOf(service.settingsManager.getWeatherServerId().orEmpty()) }
    var weatherCity by remember { mutableStateOf(service.settingsManager.getWeatherCity()) }
    var weatherServersOpen by remember { mutableStateOf(false) }
    val weatherServers = remember { service.settingsManager.getMcpServers() }

    SettingsSectionHeader(title = "Live HUD", icon = Icons.Default.Star)
    SettingsSection {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Weather in the Live HUD", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Current conditions and a short forecast, read from an MCP server you already " +
                        "configured. Refreshed every 15 minutes while the HUD is open.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                )
            }
            Switch(
                checked = weatherInHud,
                onCheckedChange = {
                    weatherInHud = it
                    service.settingsManager.saveWeatherInHudEnabled(it)
                },
            )
        }

        if (weatherInHud) {
            Spacer(modifier = Modifier.height(10.dp))
            Text("Weather server", style = MaterialTheme.typography.titleSmall)
            Text(
                "It must expose get_weather/get_forecast, or the Athens-specific " +
                    "get_athens_weather/get_athens_forecast when the city is blank.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            )
            Spacer(modifier = Modifier.height(6.dp))
            Box {
                OutlinedButton(onClick = { weatherServersOpen = true }) {
                    Text(
                        weatherServers.firstOrNull { it.id == weatherServerId }?.name
                            ?: if (weatherServers.isEmpty()) "No MCP servers configured"
                            else "Choose a server…"
                    )
                }
                DropdownMenu(
                    expanded = weatherServersOpen,
                    onDismissRequest = { weatherServersOpen = false },
                ) {
                    weatherServers.forEach { server ->
                        DropdownMenuItem(
                            text = { Text(server.name.ifBlank { server.id }) },
                            onClick = {
                                weatherServerId = server.id
                                service.settingsManager.saveWeatherServerId(server.id)
                                weatherServersOpen = false
                            },
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedTextField(
                value = weatherCity,
                onValueChange = {
                    weatherCity = it
                    service.settingsManager.saveWeatherCity(it)
                },
                label = { Text("City (blank uses the server's Athens tools)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // Upstream's section held the Quick Settings tile row and hid itself below API 33, where the
    // tile had to be pinned by hand. §9 drops the tile; the tray is its equivalent, so this section
    // comes back saying where one-tap listening actually lives on this platform — which is the thing
    // the section's absence was hiding from anyone who never reads a manual.
    SettingsSectionHeader(title = "Shortcuts", icon = Icons.Default.TouchApp)
    SettingsSection {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("One-tap listening", style = MaterialTheme.typography.bodyMedium)
            Text(
                text = "The tray icon's \u201cListen now\u201d arms the microphone without opening " +
                    "the window, and it is what turns listening off again. Nothing to pin, nothing " +
                    "to configure: the icon is there whenever Celeste is running.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text("A key, from anywhere", style = MaterialTheme.typography.bodyMedium)
            Text(
                text = "Bind a compositor shortcut to `celeste-linux --listen` and one keypress " +
                    "starts a voice turn with no window in the way. Per-desktop bindings for " +
                    "Plasma, GNOME, Xfce, sway, i3 and Hyprland are in docs/DEVICES.md.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text("Later, with the tray open", style = MaterialTheme.typography.bodyMedium)
            Text(
                text = "\u201cMute microphone\u201d in the same menu silences the microphone " +
                    "without stopping the timer, which is what you want in a meeting rather than " +
                    "quitting and losing the schedule.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
            )
        }
    }

    SettingsSectionHeader(title = "Data & Usage", icon = Icons.Default.Analytics)
    SettingsSection {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Total Session Cost", style = MaterialTheme.typography.titleMedium)
                Text("$${String.format(java.util.Locale.US, "%.6f", totalCost)}", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
            }
            Button(
                onClick = { service.resetTotalCost() },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text("Reset")
            }
        }
    }

    SettingsSectionHeader(title = "Location", icon = Icons.Default.LocationOn)
    SettingsSection {
        var userLocation by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            userLocation = service.getUserLocation() ?: ""
        }
        OutlinedTextField(
            value = userLocation,
            onValueChange = {
                userLocation = it
                service.saveUserLocation(it)
            },
            label = { Text("Assistant Location") },
            placeholder = { Text("e.g. Athens, Greece") },
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            "Optional: Used to localize news briefings and searches.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            modifier = Modifier.padding(top = 4.dp)
        )
    }
    SettingsSectionHeader(title = "History", icon = Icons.Default.History)
    var showClearConfirm by rememberSaveable { mutableStateOf(false) }
    SettingsSection {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { showClearConfirm = true },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.8f)),
                shape = RoundedCornerShape(8.dp)
            ) {
                Icon(Icons.Default.DeleteSweep, null)
                Spacer(Modifier.width(8.dp))
                Text("Clear All Messages")
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Clear History") },
            text = { Text("Are you sure you want to permanently delete all messages?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        service.clearMessages()
                        showClearConfirm = false
                        onDismiss()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Clear All")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    SettingsSectionHeader(title = "Backup & Recovery", icon = Icons.Default.CloudSync)
    SettingsSection {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = encryptExport,
                    onCheckedChange = {
                        encryptExport = it
                        exportPasswordError = null
                    }
                )
                Text("Encrypt backup with password")
            }
            if (encryptExport) {
                OutlinedTextField(
                    value = exportPassword,
                    onValueChange = {
                        exportPassword = it
                        exportPasswordError = null
                    },
                    label = { Text("Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = exportConfirmPassword,
                    onValueChange = {
                        exportConfirmPassword = it
                        exportPasswordError = null
                    },
                    label = { Text("Confirm password") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Minimum 8 characters. Encrypts API keys, server credentials and chats (AES-256-GCM, PBKDF2 key derivation).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                )
                exportPasswordError?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = excludeCredentials,
                    onCheckedChange = { excludeCredentials = it }
                )
                Text("Exclude credentials")
            }
            Text(
                EXCLUDE_CREDENTIALS_DESCRIPTION,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
            )
            OutlinedButton(
                onClick = {
                    val validated = if (encryptExport) {
                        when {
                            exportPassword.length < 8 -> {
                                exportPasswordError = "Password must be at least 8 characters."
                                false
                            }
                            exportPassword != exportConfirmPassword -> {
                                exportPasswordError = "Passwords do not match."
                                false
                            }
                            else -> {
                                exportPasswordError = null
                                pendingExportPassword = exportPassword
                                true
                            }
                        }
                    } else {
                        exportPasswordError = null
                        pendingExportPassword = null
                        true
                    }
                    if (validated) {
                        when (val d = decideExport(encryptExport, excludeCredentials)) {
                            ExportDecision.NeedsConfirmation -> showExportConfirmation = true
                            is ExportDecision.ExportNow -> exportBackup(d.excludeCredentials)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
            ) {
                Icon(Icons.Default.Save, null)
                Spacer(Modifier.width(12.dp))
                Text("Export Backup to File")
            }

            OutlinedButton(
                onClick = {
                    importBackup()
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f))
            ) {
                Icon(Icons.Default.SettingsBackupRestore, null)
                Spacer(Modifier.width(12.dp))
                Text("Import Backup from File")
            }
        }
    }
}

    // A plain-text export that would still carry credentials: ask before a file is written.
    // The three answers cover decideExport's NeedsConfirmation outcome (redacted or not) and
    // Cancel, which only closes the dialog — no file chooser, no file.
    if (showExportConfirmation) {
        AlertDialog(
            onDismissRequest = { showExportConfirmation = false },
            title = { Text("Export credentials in plain text?") },
            text = { Text("This file will contain your passwords and API keys in plain text.") },
            confirmButton = {
                Column {
                    TextButton(onClick = {
                        showExportConfirmation = false
                        exportBackup(true)
                    }) {
                        Text("Exclude credentials and export")
                    }
                    TextButton(onClick = {
                        showExportConfirmation = false
                        exportBackup(false)
                    }) {
                        Text("Export with credentials anyway")
                    }
                    TextButton(onClick = { showExportConfirmation = false }) {
                        Text("Cancel")
                    }
                }
            }
        )
    }

    // Fix #7: prompt for the password of an encrypted backup. Shown when the
    // service-side import detects the encrypted envelope; the answer resumes the
    // import coroutine on serviceScope (dialog-closure-safe).
    if (showImportPasswordDialog) {
        AlertDialog(
            onDismissRequest = {
                showImportPasswordDialog = false
                service.cancelBackupPasswordPrompt()
                importPassword = ""
            },
            title = { Text("Encrypted Backup") },
            text = {
                Column {
                    Text("This backup is encrypted. Enter the password it was exported with.")
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = importPassword,
                        onValueChange = { importPassword = it },
                        label = { Text("Password") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showImportPasswordDialog = false
                    service.submitBackupPassword(importPassword)
                    importPassword = ""
                }) {
                    Text("Import")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showImportPasswordDialog = false
                    service.cancelBackupPasswordPrompt()
                    importPassword = ""
                }) {
                    Text("Cancel")
                }
            }
        )
    }
}

/**
 * The models-screen selection after the Ollama list has (or has not) loaded.
 *
 * `modelsServerUrl` is `rememberSaveable`, so it survives an Activity recreation, while the
 * collected list it is validated against starts EMPTY on the first frame of every composition.
 * An empty list therefore means two very different things, and [loaded] is what tells them
 * apart:
 *
 *  - `loaded == false` — the collector has not delivered yet: KEEP the selection (clearing here
 *    would strand a restored selection before the list had any chance to arrive).
 *  - `loaded == true` — the list really is the server list: KEEP the URL if it is present, and
 *    CLEAR it if it is absent — including when the list is now EMPTY because the LAST server was
 *    deleted.
 *
 * Pure, so the rotation case (not loaded, restored URL), the delete case (loaded, URL gone) and
 * the delete-the-last-server case (loaded, empty) are all unit-tested without a device.
 */
internal fun modelsServerUrlAfterListLoad(
    selectedUrl: String?,
    servers: List<ServerConfig>,
    loaded: Boolean
): String? {
    if (selectedUrl == null) return null
    if (!loaded) return selectedUrl
    return if (servers.any { it.url == selectedUrl }) selectedUrl else null
}

/**
 * Servers category screen: local gateways, Ollama, image-gen endpoints, external
 * services and the knowledge base. Body of [SettingsCategoryScreen]; every list keeps
 * its add/edit/reorder/delete/test-connection behaviour unchanged.
 */
/**
 * M2's source picker: which microphone the assistant listens to.
 *
 * One device, not one per persona, and that is the difference from the output side — a persona's
 * headphones are about that conversation, but there is one room being listened to and one
 * microphone in it. The choice is stored in settings and read when a capture session opens, so
 * changing it here applies to the next session rather than to one already listening (the subtitle
 * says so; swapping a device under a running VAD loop is how one turn ends up half on one
 * microphone and half on another).
 *
 * The list is fetched **once**, off the main thread, when the screen opens: `inputs()` shells out
 * to `pactl`/`wpctl` and takes up to three seconds, so enumerating during composition would spawn
 * a process per recomposition. Until it arrives the section says it is looking, which is the
 * honest state rather than an empty picker.
 */
@Composable
internal fun AudioSettings(service: AssistantService?) {
    var devices by remember { mutableStateOf<List<AudioDevice>?>(null) }
    var selectedId by remember { mutableStateOf(service?.settingsManager?.getAudioInputDevice()) }

    LaunchedEffect(Unit) {
        devices = withContext(Dispatchers.IO) { service?.audioDevices?.inputs() }.orEmpty()
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        SettingsSectionHeader("Microphone", Icons.Default.Mic)
        SettingsSection {
            when (val found = devices) {
                null -> Text(
                    "Looking for capture devices...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
                else -> AudioDevicePickerRow(
                    title = "Input device",
                    subtitle = buildString {
                        append("Where hands-free listening and push-to-talk record from. ")
                        if (found.none { it.isDefault }) {
                            append("This machine marks no default input, so choosing one is worth doing. ")
                        }
                        append("Takes effect when listening starts.")
                    },
                    devices = found,
                    selectedId = selectedId,
                    onSelect = { id ->
                        selectedId = id
                        service?.setAudioInputDevice(id)
                    },
                )
            }
        }
    }
}

@Composable
fun ServerSettings(
    service: AssistantService,
    gateways: List<ServerConfig>,
    ollama: List<ServerConfig>,
    /** Whether [ollama] has been delivered at least once — see `modelsServerUrlAfterListLoad`. */
    ollamaLoaded: Boolean,
    imageGen: List<ServerConfig>,
    currentThemeColor: Color
) {
    val scope = rememberCoroutineScope()
    var serverStatus by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    // List-to-detail for the models screen, keyed on server URL — the same identity the
    // catalog cache uses, and the one field ServerConfig guarantees unique. Keyed by NAME
    // would break on a rename, and by nothing at all would lose the selection.
    var modelsServerUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var favoriteModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var catalog by remember { mutableStateOf<Map<String, ModelCatalogState>>(emptyMap()) }
    LaunchedEffect(service) {
        launch { service.favoriteModels.collect { favoriteModels = it } }
        launch { service.modelCatalog.collect { catalog = it } }
    }
    // Setup-context connection failures (Test Connection button, save flow, dot re-check)
    // are surfaced through this host — visible and specific, unlike the passive status dot.
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(service) {
        service.serverStatus.collect { serverStatus = it }
    }
    Box(modifier = Modifier.fillMaxWidth()) {
Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
    // Detail view for one server's models. Plain Column, no nested scroller: the category
    // page's LazyColumn remains the single scroller, exactly as RoomEditor/SkillEditor do.
    val modelsServer = modelsServerUrl?.let { url -> ollama.firstOrNull { it.url == url } }
    // A server deleted (or re-pointed) elsewhere must not strand the selection. This MUST live
    // OUTSIDE the `modelsServer != null` branch below — inside it the `modelsServer == null`
    // test can never be true, which made the guard dead code (kotlinc: "Condition is always
    // 'false'"). The decision is the pure `modelsServerUrlAfterListLoad`, which uses `ollamaLoaded`
    // to tell "the collector has not delivered yet" (keep the selection) from "the list loaded
    // and no longer has this URL" (clear it — including when the LAST server was deleted).
    LaunchedEffect(ollama, modelsServerUrl, ollamaLoaded) {
        val settled = modelsServerUrlAfterListLoad(modelsServerUrl, ollama, ollamaLoaded)
        if (settled != modelsServerUrl) modelsServerUrl = settled
    }
    if (modelsServer != null) {
        // KNOWN ISSUE (found by screenshot review on a real device, deliberately NOT fixed):
        // Servers -> Models draws TWO back arrows, stacked vertically in the header. One is
        // SettingsCategoryScreen's own ("Back to Settings", SettingsScreens.kt:525); the other
        // is ModelsHeader's inside ModelsScreen ("Back to servers", ModelScreens.kt:193). Both
        // are composed at once because this screen is used as the CONTENT of the Servers
        // category page, so the category header never goes away underneath the detail header.
        // Screenshot: /tmp/shots/30-models-doubled-arrow.png.
        //
        // Not fixed here because either fix changes navigation the picker work did not touch:
        // drop ModelsHeader's arrow and let the category arrow do both jobs (it already does),
        // or stop hosting the detail inside the category page. Both are a deliberate call for
        // whoever owns settings navigation; until then it is cosmetic only -- both arrows go
        // back to the same server list, and system back is bound to the same onBack.
        ModelsScreen(
            server = modelsServer,
            state = catalog[modelsServer.url] ?: ModelCatalogState.NotLoaded,
            healthStatus = serverStatus[modelsServer.url],
            favoriteModels = favoriteModels,
            onRefresh = { service.fetchModelCatalog(modelsServer, force = true) },
            onToggleFavorite = { service.toggleFavoriteModel(it) },
            accentColor = currentThemeColor,
            onBack = { modelsServerUrl = null }
        )
        return@Column
    }
    SettingsSectionHeader(title = "Connections", icon = Icons.Default.Dns)
    ServerListSection(
        title = "Local Gateways",
        servers = gateways,
        status = serverStatus,
        onAdd = { name: String, url: String, user: String?, pass: String?, authType: AuthType, apiKey: String?, backendType: ImageGenBackend, workflow: String?, freeMemory: Boolean -> service.addServerBase(name, url, user, pass, authType, apiKey) },
        onRemove = { service.removeServerBase(it) },
        onEdit = { old: ServerConfig, name: String, url: String, user: String?, pass: String?, authType: AuthType, apiKey: String?, backendType: ImageGenBackend, workflow: String?, freeMemory: Boolean -> service.updateServerBase(old, name, url, user, pass, authType, apiKey) },
        currentThemeColor = currentThemeColor,
        onRefreshHealth = { service.forceCheckHealth(it, true) },
        onRefreshModels = { /* Gateways don't have models */ },
        onMoveUp = { service.moveServerUp(it, false) },
        onMoveDown = { service.moveServerDown(it, false) },
        isGateway = true,
        service = service,
        snackbarHostState = snackbarHostState
    )
    ServerListSection(
        title = "Ollama Servers",
        servers = ollama,
        status = serverStatus,
        onAdd = { name: String, url: String, user: String?, pass: String?, authType: AuthType, apiKey: String?, backendType: ImageGenBackend, workflow: String?, freeMemory: Boolean -> service.addOllamaBase(name, url, user, pass, authType, apiKey) },
        onRemove = { service.removeOllamaBase(it) },
        onEdit = { old: ServerConfig, name: String, url: String, user: String?, pass: String?, authType: AuthType, apiKey: String?, backendType: ImageGenBackend, workflow: String?, freeMemory: Boolean -> service.updateOllamaBase(old, name, url, user, pass, authType, apiKey) },
        currentThemeColor = currentThemeColor,
        onRefreshHealth = { service.forceCheckHealth(it, false) },
        onRefreshModels = { service.fetchModels(it) },
        onMoveUp = { service.moveServerUp(it, true) },
        onMoveDown = { service.moveServerDown(it, true) },
        isGateway = false,
        service = service,
        snackbarHostState = snackbarHostState,
        onOpenModels = { modelsServerUrl = it.url }
    )
    SettingsSectionHeader(title = "Image Gen", icon = Icons.Default.Image)
    ImageGenSettings(
        service = service,
        imageGen = imageGen,
        status = serverStatus,
        currentThemeColor = currentThemeColor,
        snackbarHostState = snackbarHostState
    )
    SettingsSectionHeader(title = "External Services", icon = Icons.Default.Public)
    SettingsSection {
        var searxngUrl by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            searxngUrl = service.getSearxngUrl() ?: ""
        }

        OutlinedTextField(
            value = searxngUrl,
            onValueChange = {
                searxngUrl = it
                service.saveSearxngUrl(it)
            },
            label = { Text("SearXNG URL") },
            placeholder = { Text("e.g. http://192.0.2.10:8080") },
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            "Self-hosted search API for persona web capability.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            modifier = Modifier.padding(top = 4.dp)
        )
    }
    SettingsSectionHeader(title = "Knowledge Base", icon = Icons.Default.Book)
    SettingsSection {
        var ragUrl by remember { mutableStateOf("") }
        var ragUser by remember { mutableStateOf("") }
        var ragPass by remember { mutableStateOf("") }
        var docCount by remember { mutableStateOf<Int?>(null) }
        // Upload progress/outcome is hoisted to the service (StateFlow) so it
        // survives dialog closure: the upload runs on serviceScope and the
        // dialog just collects the status for display. The count display is
        // still dialog-local (transient) — reset when an upload succeeds.
        val uploadStatus by service.knowledgeUploadStatus.collectAsState()
        LaunchedEffect(uploadStatus) {
            if (uploadStatus.startsWith("Uploaded")) docCount = null
        }

        LaunchedEffect(service) {
            ragUrl = service.getRagServerUrl() ?: ""
            ragUser = service.getRagUsername() ?: ""
            ragPass = service.getRagPassword() ?: ""
        }

        OutlinedTextField(
            value = ragUrl,
            onValueChange = {
                ragUrl = it
                service.saveRagServerUrl(it)
                docCount = null
            },
            label = { Text("RAG Server URL") },
            placeholder = { Text("e.g. https://192.0.2.10:8882") },
            modifier = Modifier.fillMaxWidth()
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = ragUser,
                onValueChange = {
                    ragUser = it
                    service.saveRagUsername(it)
                },
                label = { Text("RAG Username") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = ragPass,
                onValueChange = {
                    ragPass = it
                    service.saveRagPassword(it)
                },
                label = { Text("RAG Password") },
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
        }
        Text(
            "Local RAG microservice (HTTPS with self-signed cert — approve the trust prompt on first connection). Enter the service's own username/password above. Leave blank to disable.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            modifier = Modifier.padding(top = 4.dp)
        )

        if (ragUrl.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = docCount?.let { "Documents in collection: $it" } ?: "Click refresh to check collection",
                    style = MaterialTheme.typography.bodySmall
                )
                TextButton(onClick = {
                    scope.launch {
                        docCount = null
                        when (val result = service.getKnowledgeCount(ragUrl)) {
                            is RagResult.Success -> docCount = result.value
                            is RagResult.Failure -> service._knowledgeUploadStatus.value = "Error: ${result.exception.message}"
                        }
                    }
                }) {
                    Text("Refresh")
                }
            }
        }

        // Seam 13 replaces `ActivityResultContracts.OpenMultipleDocuments()`.
        fun attachKnowledgeDocuments() {
            val files = runCatching {
                service.fileDialogs.openFiles("Attach knowledge documents")
            }.getOrNull().orEmpty()
            if (files.isEmpty()) return
            // Upload runs on serviceScope (inside the service) so closing the
            // Settings dialog can no longer cancel it and silently discard the
            // outcome; progress/result is published via knowledgeUploadStatus.
            service.uploadKnowledgeDocumentsToRag(files, ragUrl)
        }

        OutlinedButton(
            onClick = { attachKnowledgeDocuments() },
            enabled = ragUrl.isNotBlank(),
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
        ) {
            Icon(Icons.Default.UploadFile, null)
            Spacer(Modifier.width(12.dp))
            Text("Add Document")
        }

        if (uploadStatus.isNotBlank()) {
            Text(
                uploadStatus,
                style = MaterialTheme.typography.bodySmall,
                color = if (uploadStatus.startsWith("Failed") || uploadStatus.startsWith("Unsupported")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
fun ServerListSection(
    title: String,
    servers: List<ServerConfig>,
    status: Map<String, String>,
    onAdd: (String, String, String?, String?, AuthType, String?, ImageGenBackend, String?, Boolean) -> Unit,
    onRemove: (ServerConfig) -> Unit,
    onEdit: (ServerConfig, String, String, String?, String?, AuthType, String?, ImageGenBackend, String?, Boolean) -> Unit,
    onRefreshHealth: (ServerConfig) -> Unit,
    onRefreshModels: (ServerConfig) -> Unit,
    onMoveUp: (ServerConfig) -> Unit,
    onMoveDown: (ServerConfig) -> Unit,
    isGateway: Boolean,
    isImageGen: Boolean = false,
    /**
     * The backend THIS section owns. The type is a property of the section, not a field in the
     * dialog: the Image Gen screen renders one section per backend, so the "+" inside a section can
     * only create an entry of that type and there is nothing for the user to get wrong.
     */
    imageGenBackend: ImageGenBackend = DEFAULT_IMAGE_GEN_BACKEND,
    service: AssistantService,
    snackbarHostState: SnackbarHostState,
    /** The persona's accent colour, so the Models entry matches every other row here. */
    currentThemeColor: Color,
    /**
     * Opens the models screen for this server. Null for gateway and image-gen lists, which
     * have no Ollama catalog — those sections simply render no entry.
     */
    onOpenModels: ((ServerConfig) -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var editingServer by rememberSaveable(stateSaver = ServerConfigSaver) { mutableStateOf<ServerConfig?>(null) }

    // Outcome of the in-dialog "Test Connection" probe (result + the auth type actually
    // used, captured at test time so later field edits can't silently change the message).
    // Keyed to the dialog's visibility so it resets on open/close/server switch.
    var testOutcome by remember(showAddDialog, editingServer) { mutableStateOf<Pair<ServerConnectionResult, AuthType>?>(null) }
    var testInProgress by remember(showAddDialog, editingServer) { mutableStateOf(false) }

    var newName by rememberSaveable { mutableStateOf("") }
    var newUrl by rememberSaveable { mutableStateOf("") }
    var newUser by rememberSaveable { mutableStateOf("") }
    var newPass by rememberSaveable { mutableStateOf("") }
    var newAuthType by rememberSaveable { mutableStateOf(AuthType.NONE) }
    var newApiKey by rememberSaveable { mutableStateOf("") }

    // Image-gen entries only. The ComfyUI workflow sits alongside the credential fields because it
    // is part of the same entry. The workflow is held as a NON-null String ("" = none):
    // `rememberSaveable` needs a Bundle-able value, and "" is how the neighbouring
    // username/password fields already express "not set". The backend TYPE is not state here — it
    // comes from the section (see [imageGenBackend]).
    var newComfyWorkflow by rememberSaveable { mutableStateOf("") }
    // ComfyUI only, OFF by default. Held here so the dialog and the saved entry agree; the switch
    // that writes it is rendered only inside the ComfyUI branch below.
    var newFreeComfyMemory by rememberSaveable { mutableStateOf(false) }
    // Validated once per COMMITTED workflow rather than once per keystroke: this dialog recomposes
    // on every character typed into Name/URL, and re-parsing a 100 KB workflow each time would be
    // wasteful. The text only changes when the workflow editor or the file picker commits — and
    // both validate before committing, so [workflowValidation] here is a last-line guard.
    val workflowValidation = remember(newComfyWorkflow) {
        if (newComfyWorkflow.isBlank()) null else validateComfyWorkflow(newComfyWorkflow)
    }
    val workflowBlocksSave = isImageGen &&
        imageGenBackend == ImageGenBackend.COMFYUI &&
        workflowValidation is ComfyWorkflowValidation.Invalid

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            IconButton(onClick = {
                newName = ""; newUrl = ""; newUser = ""; newPass = ""
                newComfyWorkflow = ""
                newFreeComfyMemory = false
                showAddDialog = true
            }, modifier = Modifier.size(32.dp)) {
                // A real description, not null: an icon-only button with no name is unreadable to a
                // screen reader, and it is also the only stable handle a UI test has on this
                // control (there is no label text to match).
                Icon(Icons.Default.Add, contentDescription = "Add $title", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
        }

        SettingsSection {
            if (servers.isEmpty()) {
                Text("No servers configured", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), modifier = Modifier.padding(vertical = 8.dp))
            }
            servers.forEachIndexed { index, server ->
                Row(
                    modifier = Modifier.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Status Dot
                    val serverStatus = status[server.url]
                    val isOnline = serverStatus == null || !serverStatus.lowercase().contains("failed")
                    Box(
                        modifier = Modifier
                            .padding(end = 12.dp)
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (isOnline) Color.Green else Color.Red)
                            .clickable {
                                onRefreshHealth(server)
                                // The dot alone is easy to miss — also surface a specific,
                                // actionable failure message for this manual re-check.
                                scope.launch {
                                    val result = service.testServerConnection(server, isGateway, isImageGen)
                                    if (!result.success) {
                                        snackbarHostState.showSnackbar(
                                            message = "${server.name}: ${serverConnectionFailureMessage(result, server.effectiveAuthType)}",
                                            withDismissAction = true,
                                            duration = SnackbarDuration.Long
                                        )
                                    }
                                }
                            }
                    )

                    Column(modifier = Modifier.weight(1f)) {
                        Text(server.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                        // The backend is the SECTION's, so repeating it per row would be noise; the
                        // header above every row already says which type this list belongs to.
                        Text(server.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                        serverStatus?.let { err ->
                            Text(err, style = MaterialTheme.typography.labelSmall, color = if (isOnline) Color.Gray else MaterialTheme.colorScheme.error)
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { onMoveUp(server) }, enabled = index > 0, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.KeyboardArrowUp, null, modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = { onMoveDown(server) }, enabled = index < servers.size - 1, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.KeyboardArrowDown, null, modifier = Modifier.size(20.dp))
                        }

                        if (!isGateway) {
                            IconButton(onClick = { onRefreshModels(server) }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.Sync, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                            }
                        }

                        IconButton(onClick = {
                            editingServer = server
                            newName = server.name
                            newUrl = server.url
                            newUser = server.username ?: ""
                            newPass = server.password ?: ""
                            newAuthType = if (server.username.isNullOrBlank()) AuthType.NONE else server.authType
                            newApiKey = server.apiKey ?: ""
                            newComfyWorkflow = server.comfyWorkflow ?: ""
                            newFreeComfyMemory = server.freeComfyMemoryAfterImage
                        }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Edit, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = { onRemove(server) }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                        }
                    }
                }
                // The per-server Models entry, under its own server row. Only where a
                // callback was supplied (the Ollama list): gateways and image-gen servers
                // have no Ollama catalog, so no entry is rendered for them at all.
                onOpenModels?.let { open ->
                    Spacer(Modifier.height(4.dp))
                    ModelsEntryRow(server = server, accentColor = currentThemeColor, onClick = { open(server) })
                }
                if (index < servers.size - 1) {
                    HorizontalDivider(color = Color.White.copy(alpha = 0.05f))
                }
            }
        }

        // Lifted out of the dialog's confirm button so the save path — build the entry, hand it to
        // the caller, reset the fields, then probe the address that was just saved — reads as one
        // block instead of nesting inside an AlertDialog slot.
        val commitEntry: () -> Unit = {
            if (newUrl.isNotBlank()) {
                // Build the entry first: the post-save probe below reports failures through a
                // snackbar (this dialog is gone by then, so inline text would not be visible), and
                // it must probe exactly what was stored.
                val savedConfig = ServerConfig(
                    name = newName.ifBlank { "Server" },
                    url = newUrl,
                    username = newUser.ifBlank { null },
                    password = newPass.ifBlank { null },
                    authType = newAuthType,
                    apiKey = newApiKey.ifBlank { null },
                    // The section owns the type, so the entry is created as the section's backend.
                    backendType = imageGenBackend,
                    // "" means "no template", stored as null so "is one configured?" is a single
                    // test for every caller.
                    comfyWorkflow = newComfyWorkflow.ifBlank { null },
                    // Only meaningful for ComfyUI; forced off elsewhere so an A1111 entry can never
                    // carry a stale opt-in.
                    freeComfyMemoryAfterImage =
                        imageGenBackend == ImageGenBackend.COMFYUI && newFreeComfyMemory
                )
                val editing = editingServer
                if (editing != null) {
                    onEdit(editing, savedConfig.name, savedConfig.url, savedConfig.username, savedConfig.password, savedConfig.authType, savedConfig.apiKey, savedConfig.backendType, savedConfig.comfyWorkflow, savedConfig.freeComfyMemoryAfterImage)
                } else {
                    onAdd(savedConfig.name, savedConfig.url, savedConfig.username, savedConfig.password, savedConfig.authType, savedConfig.apiKey, savedConfig.backendType, savedConfig.comfyWorkflow, savedConfig.freeComfyMemoryAfterImage)
                }
                showAddDialog = false
                editingServer = null
                newName = ""; newUrl = ""; newUser = ""; newPass = ""; newAuthType = AuthType.NONE; newApiKey = ""
                newComfyWorkflow = ""
                newFreeComfyMemory = false
                scope.launch {
                    val result = service.testServerConnection(savedConfig, isGateway, isImageGen)
                    if (!result.success) {
                        snackbarHostState.showSnackbar(
                            message = "${savedConfig.name}: ${serverConnectionFailureMessage(result, savedConfig.effectiveAuthType)}",
                            withDismissAction = true,
                            duration = SnackbarDuration.Long
                        )
                    }
                }
            }
        }

        if (showAddDialog || editingServer != null) {
            val isEditing = editingServer != null
            AlertDialog(
                onDismissRequest = {
                    showAddDialog = false
                    editingServer = null
                    newName = ""; newUrl = ""; newUser = ""; newPass = ""; newAuthType = AuthType.NONE; newApiKey = ""
                    newComfyWorkflow = ""
                    newFreeComfyMemory = false
                },
                title = { Text(if (isEditing) "Edit Server" else "Add Server") },
                text = {
                    Column {
                        OutlinedTextField(value = newName, onValueChange = { newName = it }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(value = newUrl, onValueChange = { newUrl = it }, label = { Text("URL (e.g. http://192.0.2.10:8880)") }, modifier = Modifier.fillMaxWidth())

                        Spacer(Modifier.height(12.dp))
                        // Auth Type selector
                        Text("Authentication", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                        Spacer(Modifier.height(4.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AuthType.values().forEach { type ->
                                FilterChip(
                                    selected = newAuthType == type,
                                    onClick = { newAuthType = type },
                                    label = { Text(type.name.lowercase().replaceFirstChar { it.uppercase() }) }
                                )
                            }
                        }

                        if (newAuthType == AuthType.BASIC) {
                            Spacer(Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(value = newUser, onValueChange = { newUser = it }, label = { Text("Username") }, modifier = Modifier.weight(1f))
                                OutlinedTextField(value = newPass, onValueChange = { newPass = it }, label = { Text("Password") }, modifier = Modifier.weight(1f), visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                            }
                        }

                        if (newAuthType == AuthType.API_KEY) {
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(value = newApiKey, onValueChange = { newApiKey = it }, label = { Text("API Key") }, modifier = Modifier.fillMaxWidth(), visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                            // The exact wire shape, so "API key" is usable as the bearer-token
                            // mechanism an Ollama behind a token-checking proxy expects.
                            Text(
                                "Sent as: Authorization: Bearer <key>",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                                modifier = Modifier.padding(start = 4.dp, top = 4.dp)
                            )
                        }

                        if (isImageGen && imageGenBackend == ImageGenBackend.COMFYUI) {
                            Spacer(Modifier.height(12.dp))
                            ComfyWorkflowField(
                                service = service,
                                workflow = newComfyWorkflow,
                                onWorkflowChange = { newComfyWorkflow = it },
                                validation = workflowValidation,
                                accentColor = currentThemeColor
                            )
                            Spacer(Modifier.height(12.dp))
                            // Off by default and ComfyUI-only: it lives inside this branch so an
                            // A1111 entry never shows it and never stores an opt-in.
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "Free ComfyUI memory after each image",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                    )
                                    Text(
                                        "Sends one /free (unload models, release VRAM) once the image is saved. Off by default.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                    )
                                }
                                Switch(
                                    checked = newFreeComfyMemory,
                                    onCheckedChange = { newFreeComfyMemory = it }
                                )
                            }
                        }

                        Spacer(Modifier.height(12.dp))
                        // Setup-context connection probe against the fields as currently
                        // entered (nothing is saved). Result shows inline — a snackbar would
                        // render behind this dialog's scrim, so inline is the visible channel
                        // while the dialog is open.
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = {
                                    val candidate = ServerConfig(
                                        name = newName.ifBlank { "Server" },
                                        url = newUrl,
                                        username = newUser.ifBlank { null },
                                        password = newPass.ifBlank { null },
                                        authType = newAuthType,
                                        apiKey = newApiKey.ifBlank { null },
                                        // Included so "Test Connection" probes the endpoint of the
                                        // backend this SECTION owns — the entry is always created as
                                        // the section's type, so the probe and the saved entry agree.
                                        backendType = imageGenBackend
                                    )
                                    testOutcome = null
                                    testInProgress = true
                                    scope.launch {
                                        val result = service.testServerConnection(candidate, isGateway, isImageGen)
                                        testOutcome = result to candidate.effectiveAuthType
                                        testInProgress = false
                                    }
                                },
                                enabled = newUrl.isNotBlank() && !testInProgress
                            ) {
                                if (testInProgress) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                }
                                Icon(Icons.Default.Wifi, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Test Connection")
                            }
                        }
                        testOutcome?.let { (result, authUsed) ->
                            Text(
                                text = if (result.success) "Connection successful" else serverConnectionFailureMessage(result, authUsed),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (result.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        // A malformed workflow must never be stored. The editor and the file picker
                        // both refuse one before it reaches this state, so this is the last-line
                        // guard — and it is what makes "rejected on save" true no matter how the
                        // text got here.
                        enabled = newUrl.isNotBlank() && !workflowBlocksSave,
                        onClick = { commitEntry() }
                    ) { Text(if (isEditing) "Save" else "Add") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showAddDialog = false
                        editingServer = null
                        newName = ""; newUrl = ""; newUser = ""; newPass = ""; newAuthType = AuthType.NONE; newApiKey = ""
                        newComfyWorkflow = ""
                    }) { Text("Cancel") }
                }
            )
        }
    }
}
/**
 * Help text for the workflow editor.
 *
 * Deliberately states the three things a user cannot guess: which tokens exist, that a template
 * WITHOUT `%SEED%` still gets a fresh seed on every run (so Regenerate is not a no-op), and that
 * the workflow — not Celeste — owns the size, the sampler and the step count.
 */
private const val COMFY_WORKFLOW_HELP =
    "Tokens are optional — put them where your graph needs them: %PROMPT%, %NEGATIVE%, %SEED%. " +
        "%SEED% is replaced as a number. A workflow with no %SEED% still gets a fresh random seed " +
        "on every run, so Regenerate differs. The workflow owns its size, sampler and steps — " +
        "%WIDTH% and %HEIGHT% are NOT supported, so set the size inside the workflow itself."

/**
 * The workflow editor for one ComfyUI entry: a summary line, a fullscreen paste editor and a file
 * import.
 *
 * Both routes VALIDATE before committing, so the [onWorkflowChange] callback only ever receives a
 * workflow the server can execute. A rejected paste stays on screen with the reason, instead of
 * closing and dropping the text the user just waited to paste.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ComfyWorkflowField(
    // Takes the service for one thing: seam 13's dialog. Upstream needed no such parameter — the
    // `rememberLauncherForActivityResult` inside the composable got its own answer — and the
    // desktop dialog has to be asked by something that exists outside the composition.
    service: AssistantService,
    workflow: String,
    onWorkflowChange: (String) -> Unit,
    validation: ComfyWorkflowValidation?,
    accentColor: Color
) {
    val scope = rememberCoroutineScope()
    var showEditor by remember { mutableStateOf(false) }
    var commitError by remember { mutableStateOf<String?>(null) }
    var pickerError by remember { mutableStateOf<String?>(null) }

    // Read + validate the picked file, then commit.
    //
    // Upstream this had to be a launcher whose callback did the read *inside itself*, because "a
    // content URI's read grant does not survive this callback, so the bytes must be read now rather
    // than referenced for later — the same lesson the share target learned". Seam 13 hands back a
    // path to a real file, so that constraint is gone; the read-then-validate-then-commit order
    // stays because it is the order the validation wants, not because a grant expires.
    fun pickWorkflow() {
        val path = runCatching {
            service.fileDialogs.openTextFile("Choose a ComfyUI workflow")
        }.getOrNull() ?: return
        pickerError = null
        scope.launch {
            val text = withContext(Dispatchers.IO) { readComfyWorkflowText(path) }
            if (text == null) {
                pickerError = "Couldn't read that file."
                return@launch
            }
            when (val result = validateComfyWorkflow(text)) {
                is ComfyWorkflowValidation.Valid -> onWorkflowChange(text)
                is ComfyWorkflowValidation.Invalid -> pickerError = result.message
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "Workflow (API format)",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                commitError = null
                showEditor = true
            }) {
                Icon(Icons.Default.Edit, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (workflow.isBlank()) "Paste workflow" else "Edit workflow")
            }
            TextButton(onClick = { pickWorkflow() }) {
                Text("Import file")
            }
        }
        when (validation) {
            is ComfyWorkflowValidation.Invalid ->
                Text(validation.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            else -> {
                // Each warning is its own line: a template can trip both, and dropping one would
                // hide the more actionable of the two.
                val warnings = (validation as? ComfyWorkflowValidation.Valid)?.warnings ?: emptyList()
                if (ComfyWorkflowWarning.UNSUPPORTED_SIZE_TOKEN in warnings) {
                    Text(
                        comfyWorkflowWarningText(ComfyWorkflowWarning.UNSUPPORTED_SIZE_TOKEN),
                        style = MaterialTheme.typography.bodySmall,
                        color = accentColor.copy(alpha = 0.9f)
                    )
                }
                if (ComfyWorkflowWarning.NO_PROMPT_FIELD in warnings) {
                    Text(
                        comfyWorkflowWarningText(ComfyWorkflowWarning.NO_PROMPT_FIELD),
                        style = MaterialTheme.typography.bodySmall,
                        color = accentColor.copy(alpha = 0.9f)
                    )
                }
                if (workflow.isBlank()) {
                    Text(
                        "No workflow yet — this entry cannot generate until you paste one.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                } else if (warnings.isEmpty()) {
                    Text(
                        "Workflow ready.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
        pickerError?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }

    if (showEditor) {
        // A temp buffer committed only on Save, the same shape the persona editor's fullscreen
        // system-prompt dialog uses: Cancel must not lose the workflow already stored, and a
        // rejected paste must stay on screen so the user can fix one node instead of retyping.
        var tempWorkflow by remember { mutableStateOf(workflow) }
        AlertDialog(
            onDismissRequest = { showEditor = false },
            modifier = Modifier.fillMaxSize(),
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                shape = RectangleShape,
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp)
                        .imePadding(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("ComfyUI Workflow", style = MaterialTheme.typography.titleLarge)
                    Text(
                        COMFY_WORKFLOW_HELP,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    OutlinedTextField(
                        value = tempWorkflow,
                        onValueChange = {
                            tempWorkflow = it
                            commitError = null
                        },
                        label = { Text("Paste an API-format workflow") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        maxLines = Int.MAX_VALUE,
                        textStyle = LocalTextStyle.current.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp
                        )
                    )
                    commitError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { showEditor = false }) { Text("Cancel") }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                when (val result = validateComfyWorkflow(tempWorkflow)) {
                                    is ComfyWorkflowValidation.Valid -> {
                                        onWorkflowChange(tempWorkflow)
                                        showEditor = false
                                    }
                                    is ComfyWorkflowValidation.Invalid -> commitError = result.message
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = accentColor.copy(alpha = 0.8f))
                        ) { Text("Save") }
                    }
                }
            }
        }
    }
}

/**
 * The Image Gen area: the active-generator switch and the two typed sections.
 *
 * Split out of [ServerSettings] so it can be composed — and rotated — on its own in a test, and so
 * the two-section rule (an entry belongs to the section whose type it carries, and the "+" of a
 * section can only create that type) lives in one place.
 */
@Composable
internal fun ImageGenSettings(
    service: AssistantService,
    imageGen: List<ServerConfig>,
    status: Map<String, String>,
    currentThemeColor: Color,
    snackbarHostState: SnackbarHostState
) {
    // The one choice that decides which server an image request uses. Collected rather than read
    // once, so a switch made anywhere (this screen, a restored backup) is reflected immediately —
    // and it comes from the service, so it survives a rotation by construction.
    var activeImageGen by remember { mutableStateOf(DEFAULT_IMAGE_GEN_BACKEND) }
    LaunchedEffect(service) {
        service.activeImageGenBackend.collect { activeImageGen = it }
    }
    SettingsSection {
        Text(
            "Active image generator",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
        )
        Spacer(Modifier.height(8.dp))
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            ImageGenBackend.entries.forEachIndexed { index, backend ->
                SegmentedButton(
                    selected = activeImageGen == backend,
                    onClick = { service.setActiveImageGenBackend(backend) },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = ImageGenBackend.entries.size
                    ),
                    label = { Text(backend.displayName) }
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        val activeEntries = imageGen.filter { it.backendType == activeImageGen }
        if (activeEntries.isEmpty()) {
            // A hint, not an error: the switch is a valid choice that simply cannot generate yet,
            // and the fix is one row below it.
            Text(
                "No ${activeImageGen.displayName} server yet — add one below, or switch the active generator.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        } else {
            Text(
                "Image requests use “${activeEntries.first().name}”. The first entry of the active type is used, so reorder to change it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
        }
    }
    ImageGenBackend.entries.forEach { backend ->
        ServerListSection(
            // "… servers" rather than just the type name: the section header then reads as a list
            // title, and it cannot be confused with the switch option of the same name above it.
            title = "${backend.displayName} servers",
            servers = imageGen.filter { it.backendType == backend },
            status = status,
            onAdd = { name: String, url: String, user: String?, pass: String?, authType: AuthType, apiKey: String?, backendType: ImageGenBackend, workflow: String?, freeMemory: Boolean -> service.addImageGenBase(name, url, user, pass, authType, apiKey, backendType, workflow, freeMemory) },
            onRemove = { service.removeImageGenBase(it) },
            onEdit = { old: ServerConfig, name: String, url: String, user: String?, pass: String?, authType: AuthType, apiKey: String?, backendType: ImageGenBackend, workflow: String?, freeMemory: Boolean -> service.updateImageGenBase(old, name, url, user, pass, authType, apiKey, backendType, workflow, freeMemory) },
            currentThemeColor = currentThemeColor,
            onRefreshHealth = { service.forceCheckHealth(it, false, true) },
            onRefreshModels = { },
            onMoveUp = { service.moveImageGenUp(it) },
            onMoveDown = { service.moveImageGenDown(it) },
            isGateway = false,
            isImageGen = true,
            imageGenBackend = backend,
            service = service,
            snackbarHostState = snackbarHostState
        )
    }
}

/**
 * Cloud category screen: dynamic pricing, per-provider API keys and the custom-provider
 * list. Body of [SettingsCategoryScreen]; add/edit/reorder/delete/refresh unchanged.
 */
@Composable
fun CloudSettings(
    service: AssistantService,
    apis: List<CloudApiSetting>
) {
    var customApis by remember { mutableStateOf<List<CloudApiSetting>>(emptyList()) }
    var lastSync by remember { mutableLongStateOf(0L) }

    LaunchedEffect(service) {
        launch { service.customCloudApis.collect { customApis = it } }
        launch { service.lastPriceSyncTimestamp.collect { lastSync = it } }
    }

Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
    SettingsSectionHeader(title = "Cloud Providers", icon = Icons.Default.Cloud)

    SettingsSection {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Dynamic Pricing", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                val syncLabel = remember(lastSync) {
                    if (lastSync == 0L) "Never synced"
                    else "Last synced: ${java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US).format(java.util.Date(lastSync))}"
                }
                Text(
                    text = syncLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
            TextButton(onClick = { service.syncOpenRouterPricing(force = true) }) {
                Icon(Icons.Default.Refresh, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("Refresh Now")
            }
        }
    }

    apis.forEachIndexed { index, api ->
        var apiKey by remember { mutableStateOf(api.apiKey) }

        SettingsSection {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ProviderLogo(icon = api.icon, isCloud = true)
                    Spacer(Modifier.width(12.dp))
                    Text(api.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))

                    IconButton(onClick = { service.moveCloudApiUp(api) }, enabled = index > 0, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.KeyboardArrowUp, null, modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = { service.moveCloudApiDown(api) }, enabled = index < apis.size - 1, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.KeyboardArrowDown, null, modifier = Modifier.size(20.dp))
                    }
                }

                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it; service.updateCloudApi(index, api.copy(apiKey = it)) },
                    label = { Text("API Key") },
                    modifier = Modifier.fillMaxWidth(),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation()
                )

                Button(
                    onClick = { service.fetchCloudModels(api) },
                    modifier = Modifier.align(Alignment.End),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Default.Refresh, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Refresh Models", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }

    CustomCloudApiList(
        apis = customApis,
        onAdd = { name, url, key -> service.addCustomCloudApi(name, url, key) },
        onRemove = { service.removeCustomCloudApi(it) },
        onEdit = { old, new -> service.updateCustomCloudApi(old, new) },
        onRefresh = { service.fetchCloudModels(it) },
        onMoveUp = { service.moveCustomCloudApiUp(it) },
        onMoveDown = { service.moveCustomCloudApiDown(it) }
    )
}
}

// Maps a setup-context connection-test outcome to specific, actionable wording —
// deliberately distinct from the generic strings used elsewhere. Setup context only:
// chat errors keep their existing error-bubble display.
// internal so the JVM unit test (ServerConnectionMessageTest) can pin the wording.
internal fun serverConnectionFailureMessage(result: ServerConnectionResult, authType: AuthType): String {
    return when {
        // A wrong-backend address beats every other explanation: "this address doesn't seem right"
        // is true but useless when the server just told us it is the other API. Checked FIRST, so a
        // 404 or 405 that answered the other backend's probe can never fall through to the generic
        // wording below.
        result.backendMismatch != null -> result.backendMismatch
        result.httpCode == 401 || result.httpCode == 403 ->
            if (authType == AuthType.API_KEY) "Authentication failed — check your API key"
            else "Authentication failed — check your username/password"
        result.httpCode == 404 ->
            "Server responded, but this address doesn't seem right — check the URL"
        result.httpCode != null ->
            buildString {
                append("Unexpected server response: HTTP ${result.httpCode}")
                result.detail?.let { append(" — $it") }
            }
        else ->
            buildString {
                append("Couldn't reach the server — check the address and that it's running")
                result.detail?.let { append(" ($it)") }
            }
    }
}

@Composable
fun CustomCloudApiList(
    apis: List<CloudApiSetting>,
    onAdd: (String, String, String) -> Unit,
    onRemove: (CloudApiSetting) -> Unit,
    onEdit: (CloudApiSetting, CloudApiSetting) -> Unit,
    onRefresh: (CloudApiSetting) -> Unit,
    onMoveUp: (CloudApiSetting) -> Unit,
    onMoveDown: (CloudApiSetting) -> Unit
) {
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var editingApi by rememberSaveable(stateSaver = CloudApiSettingSaver) { mutableStateOf<CloudApiSetting?>(null) }

    var name by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    var key by rememberSaveable { mutableStateOf("") }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SettingsSectionHeader(title = "OpenAI-Compatible", icon = Icons.Default.SettingsInputComponent)
            IconButton(onClick = { showAddDialog = true }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Add, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
        }

        SettingsSection {
            if (apis.isEmpty()) {
                Text("No custom providers", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), modifier = Modifier.padding(vertical = 8.dp))
            }
            apis.forEachIndexed { index, api ->
                Row(
                    modifier = Modifier.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(api.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                        Text(api.baseUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { onMoveUp(api) }, enabled = index > 0, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.KeyboardArrowUp, null, modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = { onMoveDown(api) }, enabled = index < apis.size - 1, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.KeyboardArrowDown, null, modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = { onRefresh(api) }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Refresh, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = { editingApi = api; name = api.name; url = api.baseUrl; key = api.apiKey }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Edit, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = { onRemove(api) }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                        }
                    }
                }
                if (index < apis.size - 1) {
                    HorizontalDivider(color = Color.White.copy(alpha = 0.05f))
                }
            }
        }

        if (showAddDialog || editingApi != null) {
            val isEditing = editingApi != null
            AlertDialog(
                onDismissRequest = {
                    showAddDialog = false; editingApi = null
                    name = ""; url = ""; key = ""
                },
                title = { Text(if (isEditing) "Edit Provider" else "Add Provider") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("Base URL") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text("API Key") }, modifier = Modifier.fillMaxWidth())
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (url.isNotBlank() && name.isNotBlank()) {
                            if (isEditing) {
                                onEdit(editingApi!!, editingApi!!.copy(name = name, baseUrl = url, apiKey = key))
                            } else {
                                onAdd(name, url, key)
                            }
                            showAddDialog = false; editingApi = null
                            name = ""; url = ""; key = ""
                        }
                    }) { Text(if (isEditing) "Save" else "Add") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showAddDialog = false; editingApi = null
                        name = ""; url = ""; key = ""
                    }) { Text("Cancel") }
                }
            )
        }
    }
}
