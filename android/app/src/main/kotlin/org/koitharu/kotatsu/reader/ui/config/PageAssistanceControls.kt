package org.koitharu.kotatsu.reader.ui.config

import android.content.ContextWrapper
import org.koitharu.kotatsu.R
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.koitharu.kotatsu.reader.ui.ReaderActivity
import org.koitharu.kotatsu.reader.ui.epub.NovelTranslationLanguages

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PageAssistanceControls(onStarted: () -> Unit) {
    val context = LocalContext.current
    val reader = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
        .filterIsInstance<ReaderActivity>().firstOrNull() ?: return
    val session = reader.pageAssistance
    var dialog by remember { mutableStateOf("") }
    var glossaryEditor by remember { mutableStateOf(false) }
    var diagnosticsOpen by remember { mutableStateOf(false) }
    var glossaryText by remember { mutableStateOf("") }
    var retainHonorifics by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        QsActionCard(
            icon = R.drawable.ic_language,
            title = "Translate",
            subtitle = if (session.translating) "${session.detectedLanguage ?: "Detecting source"} → ${NovelTranslationLanguages.nameOf(session.language)} · On" else "Speech bubbles",
            modifier = Modifier.weight(1f),
            onConfigure = { dialog = "Translate" },
            onClick = {
                if (session.translating) session.clear()
                else if (session.configured(true)) session.startSaved(true).also { onStarted() }
                else dialog = "Translate"
            },
        )
        QsActionCard(
            icon = R.drawable.ic_voice_over,
            title = "TTS",
            subtitle = if (session.active && !session.translating) "Stop reading" else "Read aloud",
            modifier = Modifier.weight(1f),
            onConfigure = { dialog = "TTS" },
            onClick = {
                if (session.active && !session.translating) session.clear()
                else if (session.configured(false)) session.startSaved(false).also { onStarted() }
                else dialog = "TTS"
            },
        )
    }
    if (session.translating && session.hasRetryableFailure) {
        QsActionRow(R.drawable.ic_retry, "Retry failed panels", session.status) { session.retryFailed() }
        if (session.activeProviderIsAi) {
            QsActionRow(R.drawable.ic_language, "Fallback to Standard", "Keep reading with Google Translate fallback") {
                session.restartWithMode(forceStandard = true)
            }
        } else if (session.hasAiConfigured) {
            QsActionRow(R.drawable.ic_language, "Retry with AI model", "Switch back to your configured AI vision model") {
                session.restartWithMode(forceStandard = false)
            }
        }
    }
    if (session.translating) QsActionRow(R.drawable.ic_visibility, "Show original", session.status) { session.clear() }
    else session.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (dialog.isEmpty()) return
    val translate = dialog == "Translate"
    var script by remember { mutableStateOf(session.savedScript(translate)) }
    var language by remember { mutableStateOf(session.savedLanguage(translate)) }
    var readingLayout by remember { mutableStateOf(session.savedLayout(translate)) }
    ModalBottomSheet(
        onDismissRequest = { dialog = "" },
        shape = androidx.compose.foundation.shape.RoundedCornerShape(
            if (org.koitharu.kotatsu.core.prefs.UiPackRuntime.angularReader) 2.dp else 28.dp),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (translate) "Translate as you read" else "Read aloud", style = MaterialTheme.typography.headlineSmall)
            org.koitharu.kotatsu.reader.ui.RecognitionPicker(translate)
            if (translate) {
                LanguageChoice("Page language", script, listOf("auto" to "Detect automatically (all languages)") + NovelTranslationLanguages.all) { script = it }
                LanguageChoice("Translate into", language, NovelTranslationLanguages.all) { language = it }
                LanguageChoice("Comic reading order", readingLayout, listOf(
                    "auto" to "Detect automatically",
                    "rtl" to "Manga page · right to left",
                    "ltr" to "Page · left to right",
                    "webtoon" to "Webtoon · top to bottom",
                )) { readingLayout = it }
                QsActionRow(
                    R.drawable.ic_menu_book,
                    "Series glossary & characters",
                    "Names, terms, and optional male/female tags",
                ) {
                    val glossary = reader.pageTranslationGlossary()
                    glossaryText = org.koitharu.kotatsu.reader.ui.epub.translate.GlossaryText.format(glossary?.entries.orEmpty())
                    retainHonorifics = glossary?.retainHonorifics == true
                    glossaryEditor = true
                }
                QsActionRow(
                    R.drawable.ic_info,
                    "Translation diagnostics",
                    "Inspect stage timings and errors (keys redacted)",
                ) { diagnosticsOpen = true }
            } else {
                LanguageChoice("Page language", script, listOf("auto" to "Detect automatically") + NovelTranslationLanguages.all) { script = it }
                LanguageChoice("Voice language", language, NovelTranslationLanguages.all) { language = it }
                var advance by org.koitharu.kotatsu.settings.compose.rememberBooleanPref(
                    org.koitharu.kotatsu.core.prefs.AppSettings.KEY_COMIC_TTS_AUTO_ADVANCE, false)
                QsToggleRow(icon = R.drawable.ic_voice_over, title = "Auto-advance",
                    subtitle = "Off follows your scrolling. On scrolls or turns pages after speech.",
                    checked = advance, onCheckedChange = { advance = it })
            }
            QsBannerCard(
                icon = if (translate) R.drawable.ic_language else R.drawable.ic_voice_over,
                title = if (translate) "Start translating" else "Read aloud",
                subtitle = if (translate) "Use the selected recognition settings" else "Use device speech engine",
                onClick = { session.run(script, language, translate, readingLayout); dialog = ""; onStarted() },
            )
            Spacer(Modifier.height(12.dp))
        }
    }
    if (glossaryEditor) {
        AlertDialog(
            onDismissRequest = { glossaryEditor = false },
            title = { Text("Series glossary & characters") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "One mapping per line:\nJinwoo => جين وو | name | male\nCha Hae-In => تشا هاي-إن | name | female\nSystem => النظام",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = glossaryText,
                        onValueChange = { glossaryText = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 6,
                        maxLines = 10,
                        label = { Text("Source => Arabic translation") },
                    )
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("Keep meaningful honorifics", Modifier.weight(1f))
                        Switch(checked = retainHonorifics, onCheckedChange = { retainHonorifics = it })
                    }
                    Text(
                        "Leave gender omitted if unknown — Miro will never guess. Rules apply to both AI and Standard modes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    reader.savePageTranslationGlossary(glossaryText, retainHonorifics)
                    if (session.translating) session.clear()
                    glossaryEditor = false
                }) { Text("Save glossary") }
            },
            dismissButton = {
                TextButton(onClick = { glossaryEditor = false }) { Text("Cancel") }
            },
        )
    }
    if (diagnosticsOpen) {
        val report = remember(diagnosticsOpen) {
            org.koitharu.kotatsu.reader.ui.translation.TranslationDiagnostics.formatReport(30)
        }
        AlertDialog(
            onDismissRequest = { diagnosticsOpen = false },
            title = { Text("Translation diagnostics") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(report, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { diagnosticsOpen = false }) { Text("Close") } },
            dismissButton = {
                TextButton(onClick = {
                    org.koitharu.kotatsu.reader.ui.translation.TranslationDiagnostics.clear()
                    diagnosticsOpen = false
                }) { Text("Clear log") }
            },
        )
    }
}

@Composable
private fun LanguageChoice(label: String, value: String, options: List<Pair<String,String>>, choose: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    Box {
        QsActionRow(R.drawable.ic_ap_language, label, options.first { it.first == value }.second) { open = true }
        DropdownMenu(open, { open = false; query = "" }, Modifier.heightIn(max = 360.dp)) {
            Column(Modifier.width(280.dp).heightIn(max = 340.dp)) {
                if (options.size > 24) {
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        placeholder = { Text("Search languages") }, singleLine = true)
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    options.filter { query.isBlank() || it.second.contains(query, ignoreCase = true) || it.first.contains(query, ignoreCase = true) }
                        .forEach { (code, name) ->
                            DropdownMenuItem(text = { Text(name) }, onClick = { choose(code); open = false; query = "" })
                        }
                }
            }
        }
    }
}
