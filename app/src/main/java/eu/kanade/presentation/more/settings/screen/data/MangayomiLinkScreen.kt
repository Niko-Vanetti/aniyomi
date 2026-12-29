package eu.kanade.presentation.more.settings.screen.data

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.presentation.util.relativeTimeSpanString
import eu.kanade.tachiyomi.data.mangayomi.MangayomiLink
import eu.kanade.tachiyomi.data.mangayomi.MangayomiLink.LinkOutcome
import eu.kanade.tachiyomi.data.mangayomi.MangayomiLink.Problem
import eu.kanade.tachiyomi.data.mangayomi.PairingInvite
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.TextButton
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Links this phone with Mangayomi on the PC and shows how the link is doing. */
object MangayomiLinkScreen : SearchableSettings {
    private fun readResolve(): Any = MangayomiLinkScreen

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = AYMR.strings.mangayomi_link

    @Composable
    override fun getPreferences(): List<Preference> {
        val link = remember { Injekt.get<MangayomiLink>() }
        val state by link.state.collectAsState()
        return if (state.linked) linked(link, state) else unlinked(link)
    }

    @Composable
    private fun unlinked(link: MangayomiLink): List<Preference> {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val prompt = stringResource(AYMR.strings.mangayomi_link_scan_prompt)
        var waiting by remember { mutableStateOf(false) }
        var pasting by rememberSaveable { mutableStateOf(false) }

        fun link(text: String) {
            val invite = PairingInvite.parse(text)
            if (invite == null) {
                context.toast(AYMR.strings.mangayomi_link_not_a_code)
                return
            }
            waiting = true
            scope.launch {
                try {
                    val message = when (link.link(invite)) {
                        LinkOutcome.LINKED -> AYMR.strings.mangayomi_link_done
                        LinkOutcome.WRONG_CODE -> AYMR.strings.mangayomi_link_wrong_code
                        LinkOutcome.REFUSED -> AYMR.strings.mangayomi_link_refused
                        LinkOutcome.UNREACHABLE -> AYMR.strings.mangayomi_link_unreachable
                    }
                    context.toast(message)
                } catch (e: IllegalStateException) {
                    context.toast(e.message)
                } finally {
                    waiting = false
                }
            }
        }

        val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
            result.contents?.let(::link)
        }

        if (waiting) {
            AlertDialog(
                onDismissRequest = {},
                confirmButton = {},
                title = { Text(stringResource(AYMR.strings.mangayomi_link_accept)) },
                text = { Text(stringResource(AYMR.strings.mangayomi_link_accept_info)) },
            )
        }
        if (pasting) {
            var text by rememberSaveable { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { pasting = false },
                title = { Text(stringResource(AYMR.strings.mangayomi_link_paste)) },
                text = {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("mangayomi-sync://…") },
                        maxLines = 4,
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = text.isNotBlank(),
                        onClick = {
                            pasting = false
                            link(text)
                        },
                    ) { Text(stringResource(AYMR.strings.mangayomi_link_action)) }
                },
                dismissButton = {
                    TextButton(onClick = { pasting = false }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }

        return persistentListOf(
            Preference.PreferenceItem.TextPreference(
                title = stringResource(AYMR.strings.mangayomi_link_scan),
                subtitle = stringResource(AYMR.strings.mangayomi_link_scan_summary),
                onClick = {
                    scanner.launch(
                        ScanOptions()
                            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setOrientationLocked(false)
                            .setBeepEnabled(false)
                            .setPrompt(prompt),
                    )
                },
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(AYMR.strings.mangayomi_link_paste),
                subtitle = stringResource(AYMR.strings.mangayomi_link_paste_summary),
                onClick = { pasting = true },
            ),
            Preference.PreferenceItem.InfoPreference(stringResource(AYMR.strings.mangayomi_link_info)),
        )
    }

    @Composable
    private fun linked(link: MangayomiLink, state: MangayomiLink.State): List<Preference> {
        val scope = rememberCoroutineScope()
        var unlinking by rememberSaveable { mutableStateOf(false) }

        if (unlinking) {
            AlertDialog(
                onDismissRequest = { unlinking = false },
                title = { Text(stringResource(AYMR.strings.mangayomi_link_unlink)) },
                text = { Text(stringResource(AYMR.strings.mangayomi_link_unlink_info)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            unlinking = false
                            scope.launch { link.unlink() }
                        },
                    ) { Text(stringResource(AYMR.strings.mangayomi_link_unlink)) }
                },
                dismissButton = {
                    TextButton(onClick = { unlinking = false }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }

        val status = when {
            state.syncing -> stringResource(AYMR.strings.mangayomi_link_syncing)
            state.problem != null -> problem(state.problem, state.detail)
            else -> null
        }
        val last = stringResource(AYMR.strings.mangayomi_link_last, relativeTimeSpanString(state.lastSync))

        return buildList {
            add(
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(AYMR.strings.mangayomi_link_sync_now),
                    subtitle = listOfNotNull(status, last).joinToString("\n"),
                    enabled = !state.syncing,
                    onClick = { scope.launch { link.sync(manual = true) } },
                ),
            )
            add(
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(AYMR.strings.mangayomi_link_unlink),
                    onClick = { unlinking = true },
                ),
            )
            if (state.kept > 0) {
                add(
                    Preference.PreferenceItem.InfoPreference(
                        stringResource(AYMR.strings.mangayomi_link_kept, state.kept),
                    ),
                )
            }
            if (state.unmatched.isNotEmpty()) {
                val shown = state.unmatched.sorted().take(50).joinToString("\n") { "• $it" }
                val rest = state.unmatched.size - 50
                add(
                    Preference.PreferenceItem.InfoPreference(
                        listOfNotNull(
                            stringResource(AYMR.strings.mangayomi_link_unmatched) + "\n",
                            shown,
                            "… +$rest".takeIf { rest > 0 },
                        ).joinToString("\n"),
                    ),
                )
            }
            add(Preference.PreferenceItem.InfoPreference(stringResource(AYMR.strings.mangayomi_link_info)))
        }
    }

    @Composable
    private fun problem(problem: Problem, detail: String?): String = when (problem) {
        Problem.NO_WIFI -> stringResource(AYMR.strings.mangayomi_link_no_wifi)
        Problem.NOT_FOUND -> stringResource(AYMR.strings.mangayomi_link_not_found)
        Problem.REMOVED -> stringResource(AYMR.strings.mangayomi_link_removed)
        Problem.REFUSED -> stringResource(AYMR.strings.mangayomi_link_failed, detail.orEmpty())
        Problem.BACKUP -> stringResource(AYMR.strings.mangayomi_link_backup_failed, detail.orEmpty())
        Problem.OTHER -> stringResource(AYMR.strings.mangayomi_link_failed, detail.orEmpty())
    }
}
