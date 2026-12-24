package org.koitharu.kotatsu.reader.ui.epub.translate

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.net.toUri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.reader.ui.epub.NovelTranslationLanguages

/** The two questions translation asks: may this text be sent there, and what must always read the same. */
object TranslationDialogs {

	/**
	 * Shown once per provider, before the first chapter text leaves the device. [onResult] gets the redaction choices
	 * when the person approves, or null when they decline.
	 */
	fun showConsent(context: Context, request: TranslationConsentRequest, onResult: (TranslationPrivacy?) -> Unit) {
		var links = request.privacy.redactLinks
		var numbers = request.privacy.redactNumbers
		val hosts = request.provider.endpoints.map { it.toUri().host ?: it }.distinct().joinToString("\n  • ")
		val message = context.getString(
			R.string.translation_consent_message,
			request.provider.label,
			hosts,
			NovelTranslationLanguages.nameOf(request.sourceLanguage),
			NovelTranslationLanguages.nameOf(request.targetLanguage),
			request.characterCount,
			request.segmentCount,
			request.sample.trim(),
		)
		MaterialAlertDialogBuilder(context)
			.setTitle(R.string.translation_consent_title)
			.setMessage(message)
			.setMultiChoiceItems(
				arrayOf(
					context.getString(R.string.translation_redact_links),
					context.getString(R.string.translation_redact_numbers),
				),
				booleanArrayOf(links, numbers),
			) { _, which, checked -> if (which == 0) links = checked else numbers = checked }
			.setCancelable(false)
			.setPositiveButton(R.string.translation_consent_approve) { _, _ -> onResult(TranslationPrivacy(links, numbers)) }
			.setNegativeButton(R.string.translation_consent_decline) { _, _ -> onResult(null) }
			.show()
	}

	/** Review of an earlier answer: change what is held back, or take the approval back. */
	fun showPrivacySettings(
		context: Context,
		provider: TranslationProvider,
		isApproved: Boolean,
		privacy: TranslationPrivacy,
		onSave: (TranslationPrivacy) -> Unit,
		onRevoke: () -> Unit,
	) {
		var links = privacy.redactLinks
		var numbers = privacy.redactNumbers
		val hosts = provider.endpoints.map { it.toUri().host ?: it }.distinct().joinToString(", ")
		val status = context.getString(
			if (isApproved) R.string.translation_privacy_approved else R.string.translation_privacy_pending,
			hosts,
		)
		val message = "$status\n\n${context.getString(R.string.translation_keep_on_device)}"
		val builder = MaterialAlertDialogBuilder(context)
			.setTitle(R.string.translation_privacy_title)
			.setMessage(message)
			.setMultiChoiceItems(
				arrayOf(
					context.getString(R.string.translation_redact_links),
					context.getString(R.string.translation_redact_numbers),
				),
				booleanArrayOf(links, numbers),
			) { _, which, checked -> if (which == 0) links = checked else numbers = checked }
			.setPositiveButton(R.string.save) { _, _ -> onSave(TranslationPrivacy(links, numbers)) }
			.setNegativeButton(android.R.string.cancel, null)
		if (isApproved) {
			builder.setNeutralButton(R.string.translation_privacy_revoke) { _, _ -> onRevoke() }
		}
		builder.show()
	}

	/** Edits one series' glossary as text, one entry per line, and whether honorifics are kept. */
	fun showGlossaryEditor(context: Context, glossary: SeriesGlossary, onSave: (SeriesGlossary) -> Unit) {
		val density = context.resources.displayMetrics.density
		val pad = (20 * density).toInt()
		val hint = TextView(context).apply {
			text = context.getString(R.string.translation_glossary_hint)
			textSize = 13f
		}
		val input = EditText(context).apply {
			setText(GlossaryText.format(glossary.entries))
			inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
			typeface = Typeface.MONOSPACE
			gravity = Gravity.TOP or Gravity.START
			minLines = 6
			setHorizontallyScrolling(false)
		}
		val honorifics = CheckBox(context).apply {
			text = context.getString(R.string.translation_glossary_honorifics)
			isChecked = glossary.retainHonorifics
		}
		val column = LinearLayout(context).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(pad, pad / 2, pad, 0)
			addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
			addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
			addView(honorifics, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
		}
		val baseTitle = context.getString(R.string.translation_glossary_title)
		MaterialAlertDialogBuilder(context)
			.setTitle(baseTitle + (glossary.title?.let { " · $it" } ?: ""))
			.setView(ScrollView(context).apply { addView(column) })
			.setPositiveButton(R.string.save) { _, _ ->
				onSave(
					glossary.copy(
						entries = GlossaryText.parse(input.text.toString()),
						retainHonorifics = honorifics.isChecked,
					),
				)
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}
}
