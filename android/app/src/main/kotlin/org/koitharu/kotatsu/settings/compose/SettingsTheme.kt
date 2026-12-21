package org.koitharu.kotatsu.settings.compose

import android.content.res.Configuration
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.ui.pulse.PulseIndication
import org.koitharu.kotatsu.main.ui.nav.composeColorSchemeFromTheme

private const val ROND_ROUNDED = 100f

/**
 * Variable-font family that mirrors the project's `gflex_variable.ttf` with the rounded
 * ROND axis enabled. Weights here are already +1 step over PixelPlayer's reference, to
 * match the project-wide font bump.
 */
@OptIn(ExperimentalTextApi::class)
private val GoogleSansRounded: FontFamily
	@Composable
	get() = remember {
		FontFamily(
			Font(R.font.gflex_variable, weight = FontWeight.Normal, variationSettings = roundVariation(500)),
			Font(R.font.gflex_variable, weight = FontWeight.Medium, variationSettings = roundVariation(600)),
			Font(R.font.gflex_variable, weight = FontWeight.SemiBold, variationSettings = roundVariation(700)),
			Font(R.font.gflex_variable, weight = FontWeight.Bold, variationSettings = roundVariation(800)),
		)
	}

private fun roundVariation(weight: Int) = FontVariation.Settings(
	FontVariation.weight(weight),
	FontVariation.Setting("ROND", ROND_ROUNDED),
)

@Composable
private fun bumpedTypography(family: FontFamily): Typography = remember(family) {
	val noPadding = PlatformTextStyle(includeFontPadding = false)
	Typography(
		displayLarge = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Bold,
			fontSize = 48.sp, lineHeight = 56.sp, letterSpacing = 0.sp,
			platformStyle = noPadding,
		),
		displayMedium = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Bold,
			fontSize = 36.sp, lineHeight = 44.sp, letterSpacing = 0.sp,
			platformStyle = noPadding,
		),
		displaySmall = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Normal,
			fontSize = 30.sp, lineHeight = 38.sp, letterSpacing = 0.sp,
			platformStyle = noPadding,
		),
		headlineLarge = TextStyle(
			fontFamily = family, fontWeight = FontWeight.SemiBold,
			fontSize = 32.sp, lineHeight = 40.sp, letterSpacing = 0.sp,
			platformStyle = noPadding,
		),
		headlineMedium = TextStyle(
			fontFamily = family, fontWeight = FontWeight.SemiBold,
			fontSize = 28.sp, lineHeight = 36.sp, letterSpacing = 0.sp,
			platformStyle = noPadding,
		),
		headlineSmall = TextStyle(
			fontFamily = family, fontWeight = FontWeight.SemiBold,
			fontSize = 24.sp, lineHeight = 32.sp, letterSpacing = 0.sp,
			platformStyle = noPadding,
		),
		titleLarge = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Normal,
			fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = 0.sp,
			platformStyle = noPadding,
		),
		titleMedium = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Medium,
			fontSize = 18.sp, lineHeight = 24.sp, letterSpacing = 0.15.sp,
			platformStyle = noPadding,
		),
		titleSmall = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Medium,
			fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.1.sp,
			platformStyle = noPadding,
		),
		bodyLarge = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Normal,
			fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.5.sp,
			platformStyle = noPadding,
		),
		bodyMedium = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Normal,
			fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.25.sp,
			platformStyle = noPadding,
		),
		bodySmall = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Normal,
			fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.4.sp,
			platformStyle = noPadding,
		),
		labelLarge = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Medium,
			fontSize = 16.sp, lineHeight = 20.sp, letterSpacing = 0.1.sp,
			platformStyle = noPadding,
		),
		labelMedium = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Medium,
			fontSize = 14.sp, lineHeight = 16.sp, letterSpacing = 0.5.sp,
			platformStyle = noPadding,
		),
		labelSmall = TextStyle(
			fontFamily = family, fontWeight = FontWeight.Medium,
			fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = 0.5.sp,
			platformStyle = noPadding,
		),
	)
}

/**
 * The app's corner scale, mirroring the Views side (`ShapeAppearance.Kotatsu.Corner*` in
 * styles.xml) so a Compose dialog and an XML bottom sheet round identically.
 *
 * Compose's own defaults are medium=12dp / large=16dp, which is *not* what the rest of the app
 * uses — without this, every Compose card and sheet was subtly squarer than its Views twin.
 *
 * Hand-written corners in Compose snap to this one ladder: 4 (indicators), 8 (chips, thumbnails),
 * 12 (list cards, fields), 16 (cards, panels), 24 (sheets, large panels), 28 (dialogs, hero cards).
 * Prefer `MaterialTheme.shapes.*` over a literal; when a literal is needed, use one of these.
 */
private val DropSauceShapes = Shapes(
	extraSmall = RoundedCornerShape(4.dp),
	small = RoundedCornerShape(8.dp),
	medium = RoundedCornerShape(16.dp),
	large = RoundedCornerShape(24.dp),
	extraLarge = RoundedCornerShape(28.dp),
)

private fun packShapes(): Shapes {
	val pack = org.koitharu.kotatsu.core.prefs.UiPackRuntime
	if (pack.custom) {
		val r = pack.radius
		return Shapes(extraSmall = RoundedCornerShape((r / 4).dp), small = RoundedCornerShape((r / 2).dp),
			medium = RoundedCornerShape(r.dp), large = RoundedCornerShape(r.dp), extraLarge = RoundedCornerShape(r.dp))
	}
	return when {
	pack.angularSettings -> Shapes(
		extraSmall = RoundedCornerShape(0.dp), small = RoundedCornerShape(2.dp), medium = RoundedCornerShape(3.dp),
		large = RoundedCornerShape(4.dp), extraLarge = RoundedCornerShape(6.dp),
	)
	else -> DropSauceShapes
	}
}

/**
 * MaterialExpressiveTheme wrapper that pulls colors from the host Android theme and uses
 * the project's rounded variable-font typography. Use this at the top of any
 * Compose subtree we host inside an existing Fragment/Activity so it inherits
 * the user's chosen theme (Dynamic, Monet, AMOLED, etc).
 *
 * Going through [MaterialExpressiveTheme] (rather than plain `MaterialTheme`) is what gives every
 * material3 component in the app the Expressive spring motion and shapes by default — sheets,
 * dialogs, switches, sliders, chips and the nav bar all pick it up with no per-screen work.
 * Read the springs back out via `MaterialTheme.motionScheme` instead of hand-writing `spring(...)`.
 */
@Composable
fun DropSauceTheme(content: @Composable () -> Unit) {
	val ctx = LocalContext.current
	val isDark = (LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
		Configuration.UI_MODE_NIGHT_YES
	val scheme = remember(ctx, isDark, org.koitharu.kotatsu.core.prefs.UiPackRuntime.angularSettings) { composeColorSchemeFromTheme(ctx, isDark) }
	val packFont = org.koitharu.kotatsu.core.prefs.UiPackRuntime.font
	// Use Android's Arabic-capable sans-serif family for Arabic UI so glyphs, shaping and
	// line metrics stay consistent instead of mixing rounded Latin fonts with fallback glyphs.
	val isArabicUi = ctx.resources.configuration.locales[0]?.language == "ar"
	val family = if (isArabicUi) FontFamily.SansSerif else org.koitharu.kotatsu.core.prefs.Components.font?.let { androidx.compose.ui.text.font.FontFamily(it) } ?: if (packFont == null) GoogleSansRounded else remember(packFont) {
		FontFamily(
			Font(packFont.fontRes("body"), FontWeight.Normal),
			Font(packFont.fontRes("medium"), FontWeight.Medium),
			Font(packFont.fontRes("heading"), FontWeight.SemiBold),
			Font(packFont.fontRes("bold"), FontWeight.Bold),
		)
	}
	val baseType = bumpedTypography(family)
    val typography = if (org.koitharu.kotatsu.core.prefs.UiPackRuntime.angularSettings) baseType.copy(
        titleLarge = baseType.titleLarge.copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-.45).sp),
        labelSmall = baseType.labelSmall.copy(fontFamily = FontFamily.Monospace, letterSpacing = .55.sp),
        labelMedium = baseType.labelMedium.copy(fontFamily = FontFamily.Monospace, letterSpacing = .5.sp),
        labelLarge = baseType.labelLarge.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
    ) else baseType
	MaterialExpressiveTheme(
		colorScheme = scheme,
		motionScheme = MotionScheme.expressive(),
		shapes = packShapes(),
		typography = typography,
	) {
		// No ripple anywhere in Compose: presses pulse the icon/label instead (see PulseIndication)
		CompositionLocalProvider(LocalIndication provides PulseIndication, content = content)
	}
}
