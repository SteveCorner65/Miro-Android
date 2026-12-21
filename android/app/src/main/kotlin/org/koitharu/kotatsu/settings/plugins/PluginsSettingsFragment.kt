package org.koitharu.kotatsu.settings.plugins

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dagger.hilt.android.AndroidEntryPoint
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.prefs.AppSettings
import org.koitharu.kotatsu.core.prefs.ListAnimStyle
import org.koitharu.kotatsu.core.prefs.NavIconSet
import org.koitharu.kotatsu.core.prefs.NavItem
import org.koitharu.kotatsu.core.prefs.UiFont
import org.koitharu.kotatsu.core.prefs.StartupStyle
import org.koitharu.kotatsu.core.prefs.UiPack
import org.koitharu.kotatsu.core.prefs.UiPackRuntime
import org.koitharu.kotatsu.core.ui.util.ActivityRecreationHandle
import org.koitharu.kotatsu.settings.compose.BaseComposeSettingsFragment
import org.koitharu.kotatsu.settings.compose.CategoryPalette
import org.koitharu.kotatsu.settings.compose.DropSauceTheme
import org.koitharu.kotatsu.settings.compose.SettingsGroup
import org.koitharu.kotatsu.settings.compose.SettingsItem
import org.koitharu.kotatsu.settings.compose.SettingsScaffold
import org.koitharu.kotatsu.settings.compose.SettingsSwitch
import javax.inject.Inject

/**
 * Settings > Plugins, the Android twin of the desktop app's Plugins page: UI packs, Fonts, Icons, Animation and System.
 * A UI pack changes the look and the structure of the app (navigation, shapes, covers, startup screen), never what it does.
 */
@AndroidEntryPoint
class PluginsSettingsFragment : BaseComposeSettingsFragment(R.string.ds_plugins) {

	@Inject
	lateinit var settings: AppSettings

	@Inject
	lateinit var recreationHandle: ActivityRecreationHandle

	override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
		ComposeView(requireContext()).apply {
			setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
			setContent {
				DropSauceTheme {
					PluginsScreen(settings = settings, apply = {
						UiPackRuntime.refresh(settings)
						recreationHandle.recreateAll()
					})
				}
			}
		}
}

private val TABS = intArrayOf(
	R.string.ds_plugins_tab_ui, R.string.ds_plugins_tab_fonts, R.string.ds_plugins_tab_icons,
	R.string.ds_plugins_tab_animation, R.string.ds_plugins_tab_system,
)

private fun UiFont.family() = FontFamily(
	Font(fontRes("body"), FontWeight.Normal), Font(fontRes("medium"), FontWeight.Medium),
	Font(fontRes("heading"), FontWeight.SemiBold), Font(fontRes("bold"), FontWeight.Bold),
)

@Composable
private fun PluginsScreen(settings: AppSettings, apply: () -> Unit) {
	var tab by rememberSaveable { mutableIntStateOf(0) }
	var pack by remember { mutableStateOf(settings.uiPack) }
	var startupStyle by remember { mutableStateOf(settings.startupStyle) }
	var font by remember { mutableStateOf(settings.selectedFont) }
	var icons by remember { mutableStateOf(settings.selectedIcons) }
	var startup by remember { mutableStateOf(settings.isStartupAnimation) }
	var listAnim by remember { mutableStateOf(settings.isListAnimations) }
	var listStyle by remember { mutableStateOf(settings.listAnimStyle) }
	var perf by remember { mutableStateOf(settings.isPerformanceMode) }
	var readerFrost by remember { mutableStateOf(settings.isReaderFrostEnabled) }
	var topFrost by remember { mutableStateOf(settings.isTopFrostEnabled) }
	var browse by rememberSaveable { mutableStateOf(false) }
	if (browse) {
		Community(settings, { browse = false }, apply)
		return
	}

	SettingsScaffold {
		item {
			Row(
				modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
				horizontalArrangement = Arrangement.spacedBy(8.dp),
			) {
				TABS.forEachIndexed { i, res -> FilterChip(selected = tab == i, onClick = { tab = i }, label = { Text(stringResource(res)) }) }
			}
		}
		item { Spacer(Modifier.height(8.dp)) }
		when (tab) {
			0 -> {
				item { Hint(R.string.ds_pack_ui_intro) }
				item { StyleChooser(settings, true, true, apply, showImport = false) }
				item {
					SettingsGroup(title = stringResource(R.string.ds_frost_group)) {
						item { pos ->
							// The top controls only blur while the dock itself is frosted glass (set under Dock finish below)
							ToggleRow(R.string.ds_top_glass, R.string.ds_top_glass_summary, topFrost, !UiPackRuntime.grounded, pos.shape) {
								topFrost = it; settings.isTopFrostEnabled = it; UiPackRuntime.refresh(settings); apply()
							}
						}
						item { pos ->
							ToggleRow(R.string.ds_reader_glass, R.string.ds_reader_glass_summary, readerFrost, !UiPackRuntime.grounded, pos.shape) {
								readerFrost = it; settings.isReaderFrostEnabled = it; UiPackRuntime.refresh(settings)
							}
						}
					}
				}

			}
			1 -> {
				item { Hint(R.string.ds_fonts_intro) }
				(listOf(null) + UiFont.entries).forEach { f ->
					item {
						val family = remember(f, pack) { (f ?: settings.activeStyle?.font)?.family() ?: FontFamily.Default }
						PreviewCard(f?.label ?: stringResource(R.string.ds_font_default),
							if (f == null) stringResource(R.string.ds_font_default_sub) else f.kind + " · " + f.license,
							font == f, { if (font != f) { font = f; settings.uiFont = f; apply() } }) {
							Text("Aa   Chapter 01", style = MaterialTheme.typography.headlineMedium, fontFamily = family)
						}
					}
				}
			}
			2 -> {
				item { Hint(R.string.ds_icons_intro) }
				(listOf(null) + NavIconSet.entries).forEach { set ->
					item {
						PreviewCard(set?.label ?: stringResource(R.string.ds_icons_default),
							set?.license ?: stringResource(R.string.ds_icons_default_sub), icons == set,
							{ if (icons != set) { icons = set; settings.navIconSet = set; apply() } }) { IconStrip(set ?: settings.activeStyle?.icons) }
					}
				}
			}
			3 -> {
				item { Hint(R.string.ds_anim_intro) }
				item {
					SettingsGroup(title = stringResource(R.string.ds_plugins_tab_animation)) {
						item { pos ->
							ToggleRow(R.string.ds_startup_animation, R.string.ds_startup_animation_summary, startup, !perf, pos.shape) {
								startup = it; settings.isStartupAnimation = it; UiPackRuntime.refresh(settings)
							}
						}
						item { pos ->
							SettingsItem(
								title = stringResource(R.string.ds_startup_style),
								shape = pos.shape, enabled = startup && !perf,
								below = {
									Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
										StartupStyle.entries.forEach { st ->
											FilterChip(
												selected = startupStyle == st, enabled = startup && !perf,
												onClick = { startupStyle = st; settings.startupStyle = st },
												label = { Text(stringResource(when (st) { StartupStyle.DEFAULT -> R.string.ds_startup_default; StartupStyle.TERMINAL -> R.string.ds_startup_terminal; StartupStyle.RING -> R.string.ds_startup_ring })) },
											)
										}
									}
								},
							)
						}
						item { pos ->
							SettingsItem(
								title = stringResource(R.string.ds_list_animations), subtitle = stringResource(R.string.ds_list_animations_summary),
								shape = pos.shape, enabled = !perf,
								onClick = { listAnim = !listAnim; settings.isListAnimations = listAnim; UiPackRuntime.refresh(settings) },
								trailing = { SettingsSwitch(checked = listAnim, enabled = !perf, onCheckedChange = { listAnim = it; settings.isListAnimations = it; UiPackRuntime.refresh(settings) }) },

							)
						}
						item { pos ->
							ToggleRow(R.string.ds_performance_mode, R.string.ds_performance_mode_summary, perf, true, pos.shape) {
								perf = it; settings.isPerformanceMode = it; apply()
							}
						}
					}
				}
				if (listAnim && !perf) ListAnimStyle.entries.forEach { st ->
					item {
						val label = stringResource(when (st) {
							ListAnimStyle.RISE -> R.string.ds_list_anim_rise
							ListAnimStyle.FADE -> R.string.ds_list_anim_fade
							ListAnimStyle.ZOOM -> R.string.ds_list_anim_zoom
						})
						PreviewCard(label, stringResource(R.string.ds_list_animations), listStyle == st, {
							listStyle = st
							settings.listAnimStyle = st
							UiPackRuntime.refresh(settings)
						}) { MotionSample(st, true) }
					}
				}
			}
			else -> {
				item {
					SettingsGroup(title = stringResource(R.string.ds_plugins_tab_system)) {
						item { pos ->
							SettingsItem(title = stringResource(R.string.ds_system_community),
								subtitle = stringResource(R.string.settings_plugins_discover), icon = R.drawable.ic_grid,
								iconColors = CategoryPalette.forKey("appearance"), shape = pos.shape, onClick = { browse = true })
						}
					}
				}
				item {
					Text(stringResource(R.string.ds_import_group), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
				}
				item { StyleChooser(settings, false, false, apply, importOnly = true) }
				item { ComponentPicker(settings, apply) }
				item {
					SettingsGroup(title = stringResource(R.string.ds_plugins_tab_system)) {
						item { pos ->
							SettingsItem(
								title = stringResource(R.string.settings_plugins_restore_defaults), subtitle = stringResource(R.string.settings_plugins_restore_defaults_summary), shape = pos.shape,
								onClick = { settings.resetUiPacks(); pack = settings.uiPack; startupStyle = StartupStyle.DEFAULT; font = null; icons = null; apply() },
							)
						}

					}
				}
			}
		}
		item { Spacer(Modifier.height(24.dp)) }
	}
}

@Composable
private fun ToggleRow(title: Int, summary: Int, checked: Boolean, enabled: Boolean, shape: androidx.compose.ui.graphics.Shape, onChange: (Boolean) -> Unit) {
	SettingsItem(
		title = stringResource(title), subtitle = stringResource(summary), shape = shape, enabled = enabled,
		onClick = { onChange(!checked) },
		trailing = { SettingsSwitch(checked = checked, enabled = enabled, onCheckedChange = onChange) },
	)
}

@Composable
private fun Hint(res: Int) {
	Text(
		text = stringResource(res), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
		modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
	)
}
