package org.koitharu.kotatsu.home.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.widget.LinearLayout
import org.koitharu.kotatsu.image.ui.glass
import org.koitharu.kotatsu.image.ui.coverShade
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.model.getTitle
import org.koitharu.kotatsu.core.exceptions.resolve.SnackbarErrorObserver
import org.koitharu.kotatsu.core.nav.router
import org.koitharu.kotatsu.core.ui.BaseFragment
import org.koitharu.kotatsu.core.ui.dialog.buildAlertDialog
import org.koitharu.kotatsu.core.util.ext.getThemeColor
import org.koitharu.kotatsu.core.util.ext.addMenuProvider
import org.koitharu.kotatsu.core.util.ext.consumeAllSystemBarsInsets
import org.koitharu.kotatsu.core.util.ext.HapticEffect
import org.koitharu.kotatsu.core.util.ext.hapticFeedback
import org.koitharu.kotatsu.core.util.ext.observe
import org.koitharu.kotatsu.core.util.ext.observeEvent
import org.koitharu.kotatsu.core.util.ext.systemBarsInsets
import org.koitharu.kotatsu.databinding.DialogHomeFiltersBinding
import org.koitharu.kotatsu.databinding.DialogHomeSourcesBinding
import org.koitharu.kotatsu.databinding.FragmentHomeBinding
import org.koitharu.kotatsu.databinding.ItemHomeQuickButtonBinding
import org.koitharu.kotatsu.databinding.ItemHomeRowBinding
import org.koitharu.kotatsu.home.ui.adapter.HomeSourceAdapter
import org.koitharu.kotatsu.home.ui.adapter.SourceChoice
import org.koitharu.kotatsu.home.ui.adapter.HomeSpotlightAdapter
import org.koitharu.kotatsu.home.ui.model.HomeMode
import org.koitharu.kotatsu.home.ui.model.StreamingKind
import org.koitharu.kotatsu.home.ui.model.HeroItem
import org.koitharu.kotatsu.home.ui.model.HomeBannerStyle
import org.koitharu.kotatsu.home.ui.model.HomeCarousel
import org.koitharu.kotatsu.home.ui.model.HomeConfig
import org.koitharu.kotatsu.home.ui.model.HomeMetadata
import org.koitharu.kotatsu.home.ui.model.HomePoster
import org.koitharu.kotatsu.home.ui.model.HomeRow
import org.koitharu.kotatsu.home.ui.model.HomeRowKind
import org.koitharu.kotatsu.home.ui.model.HomeSectionState
import org.koitharu.kotatsu.home.ui.model.HomeUiState
import org.koitharu.kotatsu.image.ui.CoverImageView
import org.koitharu.kotatsu.main.ui.MainViewModel
import org.koitharu.kotatsu.main.ui.MainActivity
import org.koitharu.kotatsu.main.ui.owners.AppBarOwner
import org.koitharu.kotatsu.scrobbling.common.domain.model.TrackerReadingEntry
import org.koitharu.kotatsu.scrobbling.common.ui.SyncLibraryDialog
import org.koitharu.kotatsu.scrobbling.common.ui.TrackerLibraryDialog

/**
 * The Home screen: its own header (YUGEN wordmark, settings, bell, search), a banner of trending titles,
 * a "Surprise me" button, then rows of posters. The wordmark opens Yugen preferences (incognito, filters,
 * metadata, Home layout with a switch for every carousel); the bell opens Updates & feed. The Manga | Novel
 * | Anime switch lives in the book button of the bottom bar.
 */
@AndroidEntryPoint
class HomeFragment : BaseFragment<FragmentHomeBinding>(), TrackerLibraryDialog.Host {

	private val viewModel by viewModels<HomeViewModel>()
	private val mainViewModel by activityViewModels<MainViewModel>()

	private var heroItems: List<HeroItem> = emptyList()
	private var heroIndex = 0
	private var config = HomeConfig()
	private var spotSnap: androidx.recyclerview.widget.PagerSnapHelper? = null
    private val spotlightAdapter = HomeSpotlightAdapter(::openHero)

	private class RowHolder(val binding: ItemHomeRowBinding)
    private var fullShelf: androidx.compose.ui.platform.ComposeView? = null

	private val rowHolders = LinkedHashMap<String, RowHolder>()

	override fun onCreateViewBinding(inflater: LayoutInflater, container: ViewGroup?): FragmentHomeBinding {
		return FragmentHomeBinding.inflate(inflater, container, false)
	}

	override fun onViewBindingCreated(binding: FragmentHomeBinding, savedInstanceState: Bundle?) {
		super.onViewBindingCreated(binding, savedInstanceState)
		styleHeaderEarly(binding)

		// Keep the outer artwork field at half the actual display height, not a fixed phone-specific dp value.
		binding.root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                val half = (bottom - top) / 2
                binding.ambientWindow.updateLayoutParams { height = half }
                binding.heroAlt.edgeRoot.updateLayoutParams {
                    height = ((bottom - top) * .62f).toInt().coerceAtLeast((380 * resources.displayMetrics.density).toInt())
                }
            }
        }
        binding.ambientFade.coverShade(floatArrayOf(0f, .54f, .84f, 1f), 31, 71, 224, 255)
        binding.heroAlt.edgeShade.coverShade(floatArrayOf(0f, .21f, .45f, .67f, .85f, 1f), 100, 18, 58, 144, 217, 255)
        binding.ambientCover.glass(42f, brightness = .95f)
        

        // Yugen emblem + media selector + unified utility capsule; Getsu restyles these as architectural controls.
		binding.header.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionEdge(binding) }
        with(binding.header) {
			headerBrand.setOnClickListener { showYugenPreferences() }
			headerSettings.setOnClickListener { router.openSettings() }
			headerBell.setOnClickListener { router.openMangaUpdates() }
			headerMode.setOnClickListener { cycleMode(it) }
			headerMode.setOnLongClickListener { showModeMenu(it); true }
			headerSearch.setOnClickListener {
				(activity as? androidx.appcompat.app.AppCompatActivity)?.onSupportNavigateUp()
			}
		}
		mainViewModel.feedCounter.observe(viewLifecycleOwner) { binding.header.headerBellDot.isVisible = it != 0 }

		bindQuickButton(binding.buttonSuggestions, R.string.suggestions, R.drawable.ic_suggestion) {
			router.openSuggestions()
		}
		bindQuickButton(binding.buttonRandom, R.string.home_surprise_me, R.drawable.ic_dice) {
			viewModel.openRandom()
		}

		// Getsu owns four independent editorial compositions rather than re-skinning Yugen banners.
		with(binding.getsuHero) {
			getsuKinetic.setOnClickListener { currentHero()?.let(::openHero) }
			getsuKineticCta.setOnClickListener { currentHero()?.let(::openHero) }
			getsuMonolith.setOnClickListener { currentHero()?.let(::openHero) }
			getsuBentoMainArt.setOnClickListener { currentHero()?.let(::openHero) }
			getsuBentoVelocity.setOnClickListener { promote(1) }
			getsuBentoResume.setOnClickListener { promote(2) }
			getsuCinema.setOnClickListener { currentHero()?.let(::openHero) }
		}

		// Panels: tapping a small panel promotes it, the big one opens details.
		val open = View.OnClickListener { currentHero()?.let(::openHero) }
		binding.hero.panelMain.setOnClickListener(open)
		binding.hero.buttonRead.setOnClickListener(open)
		binding.hero.buttonInfo.setOnClickListener(open)
		binding.hero.panelSide1.setOnClickListener { promote(1) }
		binding.hero.panelSide2.setOnClickListener { promote(2) }
		// Card and Spotlight
		with(binding.heroAlt) {
			cardRoot.setOnClickListener(open)
			edgeRoot.setOnClickListener(open)
            edgeDetails.setOnClickListener(open)
			// Swipe the Card banner sideways to move through the titles: left = next, right = previous
			val density = resources.displayMetrics.density
			val swipe = android.view.GestureDetector(
				requireContext(),
				object : android.view.GestureDetector.SimpleOnGestureListener() {
					override fun onScroll(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, dx: Float, dy: Float): Boolean {
						if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) cardRoot.parent?.requestDisallowInterceptTouchEvent(true)
						return false
					}

					override fun onFling(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, vx: Float, vy: Float): Boolean {
						val start = e1 ?: return false
						val travelled = e2.x - start.x
						if (kotlin.math.abs(vx) > kotlin.math.abs(vy) * 1.5f && kotlin.math.abs(travelled) > 56 * density) {
							promote(if (travelled < 0) 1 else -1)
							return true
						}
						return false
					}
				},
			)
			edgeRoot.setOnTouchListener { _, e -> swipe.onTouchEvent(e) && e.actionMasked == android.view.MotionEvent.ACTION_UP }
            cardRoot.setOnTouchListener { _, event -> swipe.onTouchEvent(event) && event.actionMasked == android.view.MotionEvent.ACTION_UP }
			spotRecycler.adapter = spotlightAdapter
			val snap = androidx.recyclerview.widget.PagerSnapHelper()
            spotSnap = snap
            snap.attachToRecyclerView(spotRecycler)
			// Padding so the first and last cards can sit in the middle
			spotRecycler.addOnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
				if (right - left != oldRight - oldLeft) {
					val pad = ((right - left) - (264 * resources.displayMetrics.density).toInt()) / 2
					v.setPadding(pad.coerceAtLeast(0), v.paddingTop, pad.coerceAtLeast(0), v.paddingBottom)
                    (spotRecycler.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)
                        ?.scrollToPositionWithOffset(spotlightAdapter.startPosition() + heroIndex, 0)
				}
				v.post { scaleSpotlight() }
			}
			spotRecycler.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
				override fun onScrollStateChanged(recyclerView: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                    if (newState != 0 || heroItems.isEmpty() || !spotRecycler.isShown) return
                    val child = snap.findSnapView(recyclerView.layoutManager) ?: return
                    val pos = recyclerView.getChildAdapterPosition(child)
                    if (pos < 0) return
                    heroIndex = pos % heroItems.size
                    bindHero(binding)
                }
                override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
					scaleSpotlight()
				}
			})
		}

		binding.swipeRefreshLayout.setOnRefreshListener { viewModel.refresh() }
		viewModel.isLoading.observe(viewLifecycleOwner) { binding.swipeRefreshLayout.isRefreshing = it }
		viewModel.uiState.observe(viewLifecycleOwner) { render(binding, it) }
		viewModel.onError.observeEvent(viewLifecycleOwner, SnackbarErrorObserver(binding.scrollView, this))
		viewModel.onOpenManga.observeEvent(viewLifecycleOwner) { router.openDetails(it) }
		viewModel.onChooseSource.observeEvent(viewLifecycleOwner) { request ->
			startActivity(
				org.koitharu.kotatsu.metadata.SourceChooserActivity.intent(requireContext(), request.query, request.mode, request.metaKey),
			)
		}
		viewModel.onSearchFallback.observeEvent(viewLifecycleOwner) { query ->
			Toast.makeText(requireContext(), R.string.ds_open_not_found, Toast.LENGTH_SHORT).show()
			router.openSearch(query)
		}

		// Let the snap listener commit the Spotlight index and backdrop after the slide.
		viewLifecycleOwner.lifecycleScope.launch {
			viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
				while (true) {
					delay(HERO_INTERVAL_MS)
					if (heroItems.size < 2 || !config.autoRotate) continue
                    if (effectiveBanner(config) != HomeBannerStyle.SPOTLIGHT) {
                        promote(1)
                        continue
                    }
                    val list = binding.heroAlt.spotRecycler
                    if (!list.isShown || list.scrollState != 0 || list.isComputingLayout) continue
                    val layout = list.layoutManager ?: continue
                    val centered = spotSnap?.findSnapView(layout) ?: continue
                    val at = list.getChildAdapterPosition(centered)
                    if (at < 0) continue
                    val direction = if (list.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
                    list.smoothScrollBy(direction * layout.getDecoratedMeasuredWidth(centered).let {
                        val lp = centered.layoutParams as ViewGroup.MarginLayoutParams
                        it + lp.leftMargin + lp.rightMargin
                    }, 0, android.view.animation.DecelerateInterpolator(), 460)
				}
			}
		}
	}

	override fun onStart() {
		super.onStart()
		if (!isHidden) syncMainAppBar()
	}

	override fun onResume() {
		super.onResume()
		// Home draws its own header, so the activity's top bar (settings, search, overflow) steps aside
		if (!isHidden) {
			syncMainAppBar()
			currentHero()?.let { (activity as? MainActivity)?.updateYugenCover(it.coverUrl) }
		}
	}

	/** Switching tabs hides this fragment without stopping it, so the bar comes back (or goes) here. */
	override fun onHiddenChanged(hidden: Boolean) {
		super.onHiddenChanged(hidden)
		syncMainAppBar()
		(activity as? MainActivity)?.updateYugenCover(currentHero()?.coverUrl, visible = !hidden)
	}

	/**
	 * Not onPause: opening Settings or Updates pauses Home while it is still on screen, and bringing the bar back
	 * then made the old search bar flash for a moment. onStop comes once the other screen has covered it.
	 */
	override fun onStop() {
		(activity as? MainActivity)?.let {
			it.syncAppBarVisibility(forceShow = true)
			it.updateYugenCover(currentHero()?.coverUrl, visible = false)
		}
		super.onStop()
	}

	/**
	 * Hiding the bar with GONE left the page below it offset by the bar's old height (a gap above the header that
	 * showed up after coming back from another screen). MainActivity keeps a zero-height, invisible bar instead, and
	 * decides from the tab that is shown, because Explore collapses the bar the same way.
	 */
	private fun syncMainAppBar() {
		(activity as? MainActivity)?.syncAppBarVisibility()
	}

	override fun onDestroyView() {
        spotSnap?.attachToRecyclerView(null)
        spotSnap = null
        closeShelf()
		rowHolders.clear()
		heroItems = emptyList()
		super.onDestroyView()
	}

	private fun positionEdge(binding: FragmentHomeBinding) {
        val overlay = heroVisible && config.banner == HomeBannerStyle.EDGE &&
            config.visualTheme == org.koitharu.kotatsu.home.ui.model.HomeVisualTheme.YUGEN
        val header = binding.header.root
        header.translationZ = if (overlay) resources.displayMetrics.density * 2f else 0f
        val margin = if (overlay) -header.height - binding.layoutContent.paddingTop else 0
        val params = binding.heroAlt.root.layoutParams as LinearLayout.LayoutParams
        if (params.topMargin != margin) {
            params.topMargin = margin
            binding.heroAlt.root.layoutParams = params
        }
    }

    override fun onApplyWindowInsets(v: View, insets: WindowInsetsCompat): WindowInsetsCompat {
		val bars = insets.systemBarsInsets
		// Extra room at the bottom so the floating toggle never covers the last row
		// Room for the floating bottom bar; the Manga | Novel switch lives in the book button's menu
		// The top inset is ours now: the activity's top bar, which used to carry it, is hidden on Home
		viewBinding?.layoutContent?.setPadding(bars.left, bars.top, bars.right, bars.bottom + 112)
		viewBinding?.let { positionEdge(it) }
        return insets.consumeAllSystemBarsInsets()
	}

	// ---- Rendering ---------------------------------------------------------------------------

	private fun render(binding: FragmentHomeBinding, state: HomeUiState) {
		val modeChanged = modeShown != null && (modeShown != state.config.mode || kindShown != state.config.streamingKind)
		kindShown = state.config.streamingKind
		config = state.config
		applyHomeVisualTheme(binding, state.config)
		renderConfig(binding, state.config)
		renderHero(binding, state.hero)
		renderRows(binding, state.rows)
		bindModeChip(binding, state.config.mode, animate = modeChanged)
		modeShown = state.config.mode
		if (modeChanged) playFeedReveal(binding)
	}

	private var modeShown: HomeMode? = null
	private var kindShown: org.koitharu.kotatsu.home.ui.model.StreamingKind? = null

	private data class Destination(val mode: HomeMode, val kind: StreamingKind? = null)

    private fun destinations(): List<Destination> = buildList {
        val fixed = viewModel.streamingDefault()
        for (kind in StreamingKind.entries) {
            if (fixed == null || kind == fixed) add(Destination(HomeMode.ANIME, kind))
        }
        add(Destination(HomeMode.MANGA))
        add(Destination(HomeMode.NOVEL))
    }

    private fun Destination.selected() = mode == config.mode && (kind == null || kind == config.streamingKind)

    private fun cycleMode(anchor: View) {
        val options = destinations()
        val next = options[(options.indexOfFirst { it.selected() } + 1) % options.size]
        anchor.hapticFeedback(HapticEffect.CONFIRM)
        viewModel.setMode(next.mode, next.kind)
    }

    private fun showModeMenu(anchor: View) {
		anchor.hapticFeedback(HapticEffect.LONG_PRESS)
		val ctx = anchor.context
        val getsu = config.visualTheme.name == "GETSU"
        fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
        val list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(if (getsu) 3 else 22).toFloat()
                setStroke(dp(1), if (getsu) androidx.core.graphics.ColorUtils.setAlphaComponent(ctx.getThemeColor(androidx.appcompat.R.attr.colorPrimary), 102) else 0x55FFFFFF)
                setColor(if (getsu) 0xFF0D0E13.toInt() else 0xC0252A38.toInt())
            }
        }
        val popup = android.widget.PopupWindow(list, dp(172), ViewGroup.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        popup.isOutsideTouchable = true
        destinations().forEach { optionMode ->
            val selected = optionMode.selected()
            val option = android.widget.TextView(ctx).apply {
                text = getString(optionMode.kind?.titleRes ?: modeTitleRes(optionMode.mode)) + if (selected) "   ✓" else ""
                isSelected = selected
                isFocusable = true
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPaddingRelative(dp(16), 0, dp(12), 0)
                setTextColor(if (selected) ctx.getThemeColor(androidx.appcompat.R.attr.colorPrimary) else android.graphics.Color.WHITE)
                textSize = 15f
                if (selected) background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(if (getsu) 1 else 18).toFloat()
                    setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(ctx.getThemeColor(androidx.appcompat.R.attr.colorPrimary), if (getsu) 85 else 50))
                }
                setOnClickListener {
                    popup.dismiss()
                    if (!selected) {
                        anchor.hapticFeedback(HapticEffect.CONFIRM)
                        viewModel.setMode(optionMode.mode, optionMode.kind)
                    }
                }
            }
            list.addView(option, ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        }
        popup.showAsDropDown(anchor, 0, dp(6))
    }

    private fun modeTitleRes(mode: HomeMode) = when (mode) {
		HomeMode.ANIME -> config.streamingKind.titleRes
		HomeMode.NOVEL -> R.string.ds_mode_novel
		HomeMode.MANGA -> R.string.ds_mode_manga
	}

	/** The header chip names the mode; on a change it squashes, swaps and springs back. */
	private fun bindModeChip(binding: FragmentHomeBinding, mode: HomeMode, animate: Boolean) {
		val chip = binding.header.headerMode
		val apply = {
			val name = getString(modeTitleRes(mode))
			chip.text = name
			chip.setIconResource(R.drawable.ic_expand_more)
			chip.contentDescription = getString(R.string.ds_mode_cycle, name)
		}
		if (!animate) {
			apply()
			return
		}
		chip.animate().cancel()
		chip.animate().scaleX(0.78f).scaleY(0.78f).alpha(0.4f).setDuration(80).withEndAction {
			apply()
			chip.animate().scaleX(1f).scaleY(1f).alpha(1f)
				.setInterpolator(android.view.animation.OvershootInterpolator(2.4f))
				.setDuration(280).start()
		}.start()
	}

	/** Everything under the header fades and lifts into place, a touch later for each block. */
	private fun playFeedReveal(binding: FragmentHomeBinding) {
		val content = binding.layoutContent
		val lift = 10 * resources.displayMetrics.density
		for (i in 1 until content.childCount) {
			val v = content.getChildAt(i)
			v.animate().cancel()
			v.alpha = 0.35f
			v.translationY = lift
			v.animate().alpha(1f).translationY(0f)
				.setStartDelay(((i - 1) * 35).toLong())
				.setDuration(320)
				.setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
				.start()
		}
	}

	/**
	 * The header used to be styled only when the first page state arrived, so it first showed the layout's defaults
	 * (white icons and text) and switched to the accent a moment later. Paint the accent glass as soon as it exists.
	 */
	private fun styleHeaderEarly(binding: FragmentHomeBinding) {
		if (org.koitharu.kotatsu.core.prefs.UiPackRuntime.angularLibrary) return
		val ctx = requireContext()
		val accent = ctx.getThemeColor(androidx.appcompat.R.attr.colorPrimary)
		val tint = android.content.res.ColorStateList.valueOf(accent)
		binding.header.headerBrandIcon.imageTintList = null
		binding.header.headerBrand.background =
			org.koitharu.kotatsu.core.ui.widgets.topControlGlass(binding.header.headerBrand, circle = true)
				?: org.koitharu.kotatsu.core.ui.widgets.topControlTint(ctx, circle = true)
		binding.header.headerActions.background =
			org.koitharu.kotatsu.core.ui.widgets.topControlGlass(binding.header.headerActions)
				?: org.koitharu.kotatsu.core.ui.widgets.themedGlass(ctx)
		listOf(binding.header.headerSettings, binding.header.headerBell, binding.header.headerSearch).forEach {
			it.iconTint = tint
			it.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
		}
		binding.header.headerMode.setTextColor(accent)
		binding.header.headerMode.iconTint = tint
	}

	private fun effectiveBanner(c: HomeConfig): HomeBannerStyle = c.banner

	private fun applyHomeVisualTheme(binding: FragmentHomeBinding, c: HomeConfig) {
		val getsu = c.visualTheme == org.koitharu.kotatsu.home.ui.model.HomeVisualTheme.GETSU
		val bg = requireContext().getThemeColor(com.google.android.material.R.attr.colorSurface)
		binding.root.setBackgroundColor(bg)
		binding.scrollView.setBackgroundColor(if (getsu) bg else android.graphics.Color.TRANSPARENT)
		binding.swipeRefreshLayout.setBackgroundColor(if (getsu) bg else android.graphics.Color.TRANSPARENT)
		val ambient = !getsu && c.banner != HomeBannerStyle.EDGE
        binding.ambientWindow.isVisible = ambient
        positionEdge(binding)
        binding.header.root.setBackgroundColor(android.graphics.Color.TRANSPARENT)
		val accent = requireContext().getThemeColor(androidx.appcompat.R.attr.colorPrimary)
		binding.header.headerBrandIcon.setImageResource(if (getsu) R.drawable.ic_getsu_crest else R.drawable.ic_yugen_logo_header)
		binding.ambientCover.imageTintMode = android.graphics.PorterDuff.Mode.SRC_ATOP
		binding.ambientCover.imageTintList = android.content.res.ColorStateList.valueOf(androidx.core.graphics.ColorUtils.setAlphaComponent(accent, 48))
		binding.header.headerBrandIcon.imageTintList = if (getsu) android.content.res.ColorStateList.valueOf(accent) else null
		binding.header.headerBrand.background = androidx.core.content.ContextCompat.getDrawable(
			requireContext(), if (getsu) R.drawable.bg_getsu_header_mark else R.drawable.bg_yugen_frost_circle,
		)
		binding.header.headerMode.setTextColor(if (getsu) requireContext().getThemeColor(com.google.android.material.R.attr.colorOnSurface) else accent)
		binding.header.headerMode.icon = androidx.core.content.ContextCompat.getDrawable(requireContext(), R.drawable.ic_expand_more)
		binding.header.headerMode.iconTint = android.content.res.ColorStateList.valueOf(accent)
		binding.header.headerMode.backgroundTintList = android.content.res.ColorStateList.valueOf(
			if (getsu) requireContext().getThemeColor(com.google.android.material.R.attr.colorSurfaceContainer) else androidx.core.graphics.ColorUtils.setAlphaComponent(androidx.core.graphics.ColorUtils.blendARGB(bg, accent, org.koitharu.kotatsu.core.prefs.UiPackRuntime.tint), 205),
		)
		binding.header.headerMode.strokeColor = android.content.res.ColorStateList.valueOf(
			androidx.core.graphics.ColorUtils.setAlphaComponent(accent, if (getsu) 100 else 85),
		)
		// The Manga/Novel pill is one of the top controls: same frosted (or AMOLED gray) glass as the buttons beside it
		if (!getsu) org.koitharu.kotatsu.core.ui.widgets.topControlGlass(binding.header.headerMode)?.let { glass ->
			binding.header.headerMode.backgroundTintList = null
			binding.header.headerMode.background = glass
		}
		binding.header.headerMode.cornerRadius = (resources.displayMetrics.density * if (getsu) 4f else 24f).toInt()
		binding.header.headerActions.background = if (getsu) null else {
			org.koitharu.kotatsu.core.ui.widgets.topControlGlass(binding.header.headerActions)
				?: org.koitharu.kotatsu.core.ui.widgets.themedGlass(requireContext())
		}
		if (!getsu) binding.header.headerBrand.background =
			org.koitharu.kotatsu.core.ui.widgets.topControlGlass(binding.header.headerBrand, circle = true)
				?: org.koitharu.kotatsu.core.ui.widgets.topControlTint(requireContext(), circle = true)
		listOf(binding.header.headerSettings, binding.header.headerBell, binding.header.headerSearch).forEach { button ->
			button.iconTint = android.content.res.ColorStateList.valueOf(accent)
			button.backgroundTintList = android.content.res.ColorStateList.valueOf(
				if (getsu) requireContext().getThemeColor(com.google.android.material.R.attr.colorSurfaceContainer) else android.graphics.Color.TRANSPARENT,
			)
			button.cornerRadius = (resources.displayMetrics.density * if (getsu) 3f else 20f).toInt()
		}
		listOf(binding.buttonSuggestions.quickRoot, binding.buttonRandom.quickRoot).forEach { card ->
			card.radius = resources.displayMetrics.density * if (getsu) 3f else 22f
			card.strokeWidth = if (getsu) resources.displayMetrics.density.toInt() else 0
			card.setStrokeColor(android.content.res.ColorStateList.valueOf(if (getsu) android.graphics.Color.rgb(48, 50, 58) else android.graphics.Color.TRANSPARENT))
			card.setCardBackgroundColor(if (getsu) requireContext().getThemeColor(com.google.android.material.R.attr.colorSurfaceContainer) else android.graphics.Color.TRANSPARENT)
		}
		binding.heroAlt.cardRoot.apply {
			radius = if (getsu) resources.displayMetrics.density * 4f else resources.displayMetrics.density * 28f
			strokeWidth = resources.displayMetrics.density.toInt()
			setStrokeColor(android.content.res.ColorStateList.valueOf(
				if (getsu) requireContext().getThemeColor(androidx.appcompat.R.attr.colorPrimary) else 0x36FFFFFF,
			))
		}
		binding.heroAlt.textCardBadge.setTextColor(accent)
		binding.heroAlt.textCardTitle.typeface = if (getsu) android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD) else android.graphics.Typeface.DEFAULT_BOLD
		binding.heroAlt.textEdgeBadge.setTextColor(accent)
		binding.heroAlt.textEdgeTitle.typeface = if (getsu) android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD) else android.graphics.Typeface.DEFAULT_BOLD
	}

	private fun renderConfig(binding: FragmentHomeBinding, c: HomeConfig) {
		val getsu = c.visualTheme == org.koitharu.kotatsu.home.ui.model.HomeVisualTheme.GETSU
		if (getsu) {
			binding.getsuHero.root.isVisible = heroVisible
			binding.hero.heroRoot.isVisible = false
			binding.heroAlt.altRoot.isVisible = false
			binding.getsuHero.getsuKinetic.isVisible = c.getsuBanner == org.koitharu.kotatsu.home.ui.model.GetsuBannerStyle.KINETIC
			binding.getsuHero.getsuMonolith.isVisible = c.getsuBanner == org.koitharu.kotatsu.home.ui.model.GetsuBannerStyle.MONOLITH
			binding.getsuHero.getsuBento.isVisible = c.getsuBanner == org.koitharu.kotatsu.home.ui.model.GetsuBannerStyle.BENTO
			binding.getsuHero.getsuCinema.isVisible = c.getsuBanner == org.koitharu.kotatsu.home.ui.model.GetsuBannerStyle.CINEMA
			return
		}
		binding.getsuHero.root.isVisible = false
		val panels = c.banner == HomeBannerStyle.PANELS
		binding.hero.heroRoot.isVisible = panels && heroVisible
		binding.heroAlt.altRoot.isVisible = !panels && heroVisible
		binding.heroAlt.cardRoot.isVisible = c.banner == HomeBannerStyle.CARD
		
		
		binding.heroAlt.edgeRoot.isVisible = c.banner == HomeBannerStyle.EDGE
		binding.heroAlt.spotRecycler.isVisible = c.banner == HomeBannerStyle.SPOTLIGHT
	}

	private var heroVisible = true

	private fun renderHero(binding: FragmentHomeBinding, state: HomeSectionState<HeroItem>) {
		heroVisible = state !is HomeSectionState.Hidden
		renderConfig(binding, config)
		val getsu = config.visualTheme == org.koitharu.kotatsu.home.ui.model.HomeVisualTheme.GETSU
		val panels = !getsu && config.banner == HomeBannerStyle.PANELS
		binding.hero.heroProgress.isVisible = panels && state is HomeSectionState.Loading
		binding.heroAlt.edgeDetails.isVisible = state is HomeSectionState.Content && state.items.isNotEmpty()
        binding.heroAlt.altProgress.isVisible = !getsu && !panels && state is HomeSectionState.Loading
		if (state is HomeSectionState.Content) {
			val changed = state.items.map { it.key } != heroItems.map { it.key }
			heroItems = state.items
			if (changed) heroIndex = 0
			bindHero(binding)
			spotlightAdapter.submit(state.items)
			binding.heroAlt.spotRecycler.post {
				// A new set of titles starts the endless carousel over at the first one
				if (changed) {
					(binding.heroAlt.spotRecycler.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)
						?.scrollToPositionWithOffset(spotlightAdapter.startPosition(), 0)
				}
				scaleSpotlight()
			}
		}
		// The quick buttons borrow cover art from titles further down the list.
		val extras = (state as? HomeSectionState.Content)?.items.orEmpty().drop(3)
		extras.getOrNull(0)?.let { binding.buttonSuggestions.quickImage.loadHero(it, banner = false) }
		extras.getOrNull(1)?.let { binding.buttonRandom.quickImage.loadHero(it, banner = false) }
	}

	private fun bindHero(binding: FragmentHomeBinding) {
		val n = heroItems.size
		if (n == 0) return
		val main = heroItems[heroIndex % n]
		if (!isHidden) (activity as? MainActivity)?.updateYugenCover(main.coverUrl)
		val badge = main.badge ?: getString(R.string.home_trending_badge, (heroIndex % n) + 1)
		val genre = main.genres.firstOrNull()?.uppercase().orEmpty()
		if (config.visualTheme == org.koitharu.kotatsu.home.ui.model.HomeVisualTheme.GETSU) {
			bindGetsuHero(binding, main, badge, genre)
			return
		}
		if (config.visualTheme == org.koitharu.kotatsu.home.ui.model.HomeVisualTheme.YUGEN) {
			binding.ambientCover.loadHero(main, banner = true)
			binding.ambientCover.scaleX = 1.32f
			binding.ambientCover.scaleY = 1.32f
		}
		// The book icon / "Read" is for manga and novels; anime gets a play icon / "Watch".
		val anime = config.mode == HomeMode.ANIME
		binding.hero.buttonRead.setImageResource(if (anime) R.drawable.ic_play else R.drawable.ic_read)
		binding.hero.buttonRead.contentDescription = getString(if (anime) R.string.watch else R.string.read)
		when (effectiveBanner(config)) {
			HomeBannerStyle.PANELS -> {
				val hero = binding.hero
                val changed = hero.heroSpread.tag != null && hero.heroSpread.tag != main.key
                hero.heroSpread.tag = main.key
                val panels = listOf(hero.imageMain, hero.imageSide1, hero.imageSide2)
                if (changed && hero.heroSpread.isShown && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    for (image in panels) {
                        val previous = image.drawable?.constantState?.newDrawable()?.mutate() ?: continue
                        if (image.width == 0 || image.height == 0) continue
                        // Clip the outgoing art to the same card and fade all three covers together.
                        val parent = image.parent as? ViewGroup ?: continue
                        val layer = android.widget.ImageView(image.context).apply {
                            scaleType = image.scaleType
                            setImageDrawable(previous)
                            layout(image.left, image.top, image.right, image.bottom)
                        }
                        parent.addView(layer, parent.indexOfChild(image) + 1, image.layoutParams)
                        layer.animate().alpha(0f).setDuration(360)
                            .setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
                            .withEndAction { parent.removeView(layer) }.start()
                    }
                    listOf(hero.textTitle, hero.textGenre, hero.textBadge).forEach { text ->
                        text.animate().cancel()
                        text.alpha = 0f
                        text.translationY = 6 * resources.displayMetrics.density
                        text.animate().alpha(1f).translationY(0f).setDuration(340)
                            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
                    }
                }
                hero.imageMain.loadHero(main, banner = false)
				hero.textBadge.text = badge
				hero.textTitle.text = main.title
				hero.textGenre.text = genre
				// Side panels are the next two titles; with fewer than 3 they hide rather than repeat a cover.
				val side1 = if (n > 1) heroItems[(heroIndex + 1) % n] else null
				val side2 = if (n > 2) heroItems[(heroIndex + 2) % n] else null
				hero.panelSide1.isVisible = side1 != null
				hero.panelSide2.isVisible = side2 != null
				side1?.let { hero.imageSide1.loadHero(it, banner = false) }
				side2?.let { hero.imageSide2.loadHero(it, banner = false) }
			}

			HomeBannerStyle.CARD -> with(binding.heroAlt) {
				imageCardBg.loadBackdrop(main)
				imageCard.loadHero(main, banner = false)
				textCardBadge.text = badge + (main.rating?.takeIf { it > 0f }?.let { "   \u2605 " + String.format(java.util.Locale.US, "%.1f", it) }.orEmpty())
				textCardTitle.text = main.title
				textCardGenre.text = main.genres.take(3).joinToString(" \u00b7 ")
				renderDots(dotsCard, n, heroIndex % n)
			}

			HomeBannerStyle.EDGE -> with(binding.heroAlt) {
				if (imageEdge.tag != main.key) {
                    val previous = imageEdge.drawable?.constantState?.newDrawable(resources)
                    imageEdge.tag = main.key
                    edgePrevious.animate().cancel()
                    edgePrevious.setImageDrawable(previous)
                    edgePrevious.alpha = 1f
                    imageEdge.loadHero(main, banner = false)
                    if (previous != null) {
                        edgePrevious.animate().alpha(0f).setStartDelay(130).setDuration(560)
                            .withEndAction { edgePrevious.setImageDrawable(null) }.start()
                        listOf(textEdgeTitle, textEdgeGenre).forEach { label ->
                            label.alpha = 0f
                            label.animate().alpha(1f).setStartDelay(100).setDuration(480).start()
                        }
                    }
                }
                textEdgeBadge.isVisible = false
                textEdgeTitle.text = main.title
                textEdgeGenre.text = main.genres.take(3).joinToString("  ·  ").ifEmpty { badge }
                renderDots(dotsEdge, n, heroIndex % n)
			}
			HomeBannerStyle.SPOTLIGHT -> Unit // the adapter shows every title
		}
	}


	/** Populate Getsu's own editorial hero system. Its four layouts are not aliases for Yugen banners. */
	private fun bindGetsuHero(binding: FragmentHomeBinding, main: HeroItem, badge: String, genre: String) {
		val n = heroItems.size
		val next = heroItems.getOrNull((heroIndex + 1) % n.coerceAtLeast(1))
		val after = heroItems.getOrNull((heroIndex + 2) % n.coerceAtLeast(1))
		val rating = main.rating?.takeIf { it > 0f }?.let { "★ " + String.format(java.util.Locale.US, "%.1f", it) }.orEmpty()
		val meta = listOf(rating, badge.uppercase()).filter { it.isNotBlank() }.joinToString("  ·  ")
		with(binding.getsuHero) {
			getsuKineticTotal.text = n.toString().padStart(2, '0')
            getsuKineticArt.loadHero(main, banner = false)
			getsuKineticIndex.text = String.format(java.util.Locale.US, "%02d", (heroIndex % n) + 1)
			getsuKineticCounter.text = String.format(java.util.Locale.US, "%02d / %02d  ·  FEATURED", (heroIndex % n) + 1, n)
			getsuKineticMeta.text = meta.ifBlank { genre }
			getsuKineticCta.text = "VIEW DETAILS →"
            getsuKineticTitle.text = main.title.uppercase()
			getsuKineticGenres.text = main.genres.take(3).joinToString("  /  ") { it.uppercase() }
			getsuKineticSynopsis.text = main.description.orEmpty()
			getsuMonolithArt.loadHero(main, banner = true)
			getsuMonolithTitle.text = main.title
			getsuMonolithCount.text = badge.uppercase()
			getsuMonolithMeta.text = meta.ifBlank { genre }
			getsuBentoMainArt.loadHero(main, banner = false)
			getsuBentoMainTitle.text = main.title
			next?.let {
				getsuBentoVelocityArt.loadHero(it, banner = false)
				getsuBentoVelocityTitle.text = it.title
			}
			after?.let {
				getsuBentoResumeArt.loadHero(it, banner = false)
				getsuBentoResumeTitle.text = it.title
			}
			getsuCinemaArt.loadHero(main, banner = true)
			getsuCinemaTitle.text = main.title
			getsuCinemaMeta.text = meta.ifBlank { genre }
			getsuCinemaSynopsis.text = main.description.orEmpty()
		}
	}

	/** Art and Blur share the same backdrop, with the portrait as a fallback. */
    private fun CoverImageView.loadBackdrop(item: HeroItem) {
        val useBanner = org.koitharu.kotatsu.home.ui.model.hasDistinctArt(item.coverUrl, item.bannerUrl)
        glass(if (useBanner) 0f else 24f)
        scaleX = if (useBanner) 1f else 1.16f
        scaleY = scaleX
        loadHero(item, banner = useBanner)
    }

    /** Pager dots: the current one is wider. */
	private fun renderDots(container: LinearLayout, count: Int, index: Int) {
		val density = resources.displayMetrics.density
		fun px(dp: Int) = (dp * density).toInt()
		if (container.childCount != count) {
			container.removeAllViews()
			repeat(count) {
				container.addView(
					View(container.context).apply {
						background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_home_dot)
						layoutParams = LinearLayout.LayoutParams(px(6), px(6)).apply { marginEnd = px(5) }
					},
				)
			}
		}
		for (i in 0 until count) {
			val dot = container.getChildAt(i)
			dot.isSelected = i == index
			dot.backgroundTintList = if (i == index) android.content.res.ColorStateList.valueOf(
				container.context.getThemeColor(androidx.appcompat.R.attr.colorPrimary),
			) else null
			dot.layoutParams = (dot.layoutParams as LinearLayout.LayoutParams).apply { width = px(if (i == index) 18 else 6) }
		}
	}

	/** The card in the middle is full size; the ones peeking in from the sides shrink and fade. */
	private fun scaleSpotlight() {
		val rv = viewBinding?.heroAlt?.spotRecycler ?: return
		val half = rv.width / 2f
		if (half <= 0f) return
		for (i in 0 until rv.childCount) {
			val child = rv.getChildAt(i)
			val distance = (kotlin.math.abs((child.left + child.right) / 2f - half) / half).coerceIn(0f, 1f)
			val scale = 1f - 0.12f * distance
			child.scaleX = scale
			child.scaleY = scale
			child.alpha = 1f - 0.45f * distance
		}
	}

	/** Cover for a title from a source (needs that source's headers) or from a tracker/metadata provider. */
	private fun CoverImageView.loadHero(item: HeroItem, banner: Boolean) {
		val url = if (banner) item.bannerUrl?.takeIf { it.isNotBlank() } ?: item.coverUrl else item.coverUrl
		val manga = item.manga
		if (manga != null && url == manga.coverUrl) setImageAsync(url, manga) else setImageAsync(url)
	}

	private fun currentHero(): HeroItem? = heroItems.getOrNull(heroIndex % heroItems.size.coerceAtLeast(1))

	/** Titles from a source open directly; titles that only have names are found in the sources first. */
	private fun openHero(item: HeroItem) {
		val manga = item.manga
		val meta = item.meta
		when {
			manga != null -> router.openDetails(manga)
			meta != null && viewModel.opensTrackerFirst ->
				router.openMetaDetails(meta, item.title, item.coverUrl, item.bannerUrl)
			meta != null -> viewModel.openMeta(meta, item.names, item.title)
			else -> viewModel.openByNames(item.names.ifEmpty { listOf(item.title) })
		}
	}

	/** Moves the banner by [offset] titles, wrapping round in either direction. */
	private fun promote(offset: Int) {
		val binding = viewBinding ?: return
		val n = heroItems.size
		if (n <= 1) return
		heroIndex = ((heroIndex + offset) % n + n) % n
		bindHero(binding)
	}

	private fun renderRows(binding: FragmentHomeBinding, rows: List<HomeRow>) {
		val container = binding.rowsContainer
		val wanted = rows.map { it.id }
		// Drop rows that are gone, keep the survivors so scroll positions survive an update.
		rowHolders.keys.filter { it !in wanted }.forEach { id ->
			rowHolders.remove(id)?.let { container.removeView(it.binding.root) }
		}
		rows.forEachIndexed { index, row ->
			val holder = rowHolders.getOrPut(row.id) { createRow(container) }
			if (container.getChildAt(index) !== holder.binding.root) {
				container.removeView(holder.binding.root)
				container.addView(holder.binding.root, index)
			}
			bindRow(holder, row)
		}
	}

	private fun createRow(container: ViewGroup): RowHolder {
		val rowBinding = ItemHomeRowBinding.inflate(layoutInflater, container, false)
		return RowHolder(rowBinding)
	}

	private fun bindRow(holder: RowHolder, row: HomeRow) {
		val b = holder.binding
		b.textTitle.text = if (row.title != null) {
			row.title
		} else if (row.titleArgRes != 0) {
			getString(row.titleRes, getString(row.titleArgRes))
		} else {
			getString(row.titleRes)
		}
		val loading = row.state is HomeSectionState.Loading
        b.progress.isVisible = loading
        b.shelf.isVisible = row.state is HomeSectionState.Content
        val getsu = config.visualTheme.name == "GETSU"
        if (getsu) {
            b.textTitle.typeface = android.graphics.Typeface.MONOSPACE
            b.textTitle.textSize = 16f
            b.textTitle.isAllCaps = true
            b.buttonSeeAll.isAllCaps = true
        }
        val items = (row.state as? HomeSectionState.Content)?.items.orEmpty()
        
        val local = row.kind == HomeRowKind.LOCAL
        val style = if (local) config.continueStyle else config.shelfStyle
        val art = heroItems.associateBy { it.title }
        b.shelf.setContent {
            org.koitharu.kotatsu.settings.compose.DropSauceTheme {
                HomeShelf(if (row.kind == HomeRowKind.FAVOURITES) items.take(20) else items, style, getsu, art, viewModel::resolveEpisode) { poster ->
                    if (local && poster.manga != null) router.openReader(poster.manga) else onPosterClick(poster)
                }
            }
        }
        b.buttonSeeAll.isVisible = true
        b.buttonSeeAll.isEnabled = items.isNotEmpty() || local
        b.buttonSeeAll.contentDescription = "${b.buttonSeeAll.text} · ${b.textTitle.text}"
        b.buttonSeeAll.setOnClickListener {
            when (row.kind) {
                HomeRowKind.LOCAL -> (activity as? org.koitharu.kotatsu.main.ui.MainActivity)?.showHomeHistory()
                HomeRowKind.UPDATES -> router.openMangaUpdates()
                HomeRowKind.SYNC -> SyncLibraryDialog.show(childFragmentManager, config.mode == HomeMode.ANIME)
                HomeRowKind.TRACKER -> items.firstOrNull()?.trackerEntry?.service
                    ?.let { TrackerLibraryDialog.show(childFragmentManager, it, config.mode == HomeMode.ANIME, config.isTvMovies) }
                    ?: showShelfGrid(b.textTitle.text, items)
                else -> showShelfGrid(b.textTitle.text, items)
            }
        }
    }

    private fun closeShelf() {
        val page = fullShelf ?: return
        (page.parent as? ViewGroup)?.removeView(page)
        fullShelf = null
    }

    private fun showShelfGrid(title: CharSequence, items: List<HomePoster>) {
        closeShelf()
        val host = requireActivity().findViewById<ViewGroup>(android.R.id.content)
        val page = androidx.compose.ui.platform.ComposeView(requireContext())
        fullShelf = page
        page.isClickable = true
        page.elevation = 32 * resources.displayMetrics.density
        page.setContent {
            org.koitharu.kotatsu.settings.compose.DropSauceTheme {
                androidx.activity.compose.BackHandler { closeShelf() }
                ShelfPage(title.toString(), items, config.visualTheme.name == "GETSU", ::closeShelf, ::onPosterClick)
            }
        }
        host.addView(page, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun onPosterClick(poster: HomePoster) {
		val entry = poster.trackerEntry
		when {
			poster.manga != null -> router.openDetails(poster.manga)
			poster.meta != null && viewModel.opensTrackerFirst ->
				router.openMetaDetails(poster.meta, poster.title, poster.coverUrl, null)
			poster.meta != null -> viewModel.openMeta(poster.meta, poster.altTitles, poster.title)
			// Already linked to a manga in the library: go straight to it.
			poster.localMangaId != null -> viewModel.openStored(poster.localMangaId, entry, poster.altTitles)
			// Only the tracker (or AniList metadata) knows this title: find it in the sources by every name it has.
			entry != null -> viewModel.openTrackerEntry(entry)
			poster.altTitles.isNotEmpty() -> viewModel.openByNames(poster.altTitles)
		}
	}

	override fun onLibraryEntryClick(entry: TrackerReadingEntry, localMangaId: Long?) {
		if (localMangaId != null) {
			viewModel.openStored(localMangaId, entry, listOf(entry.title))
		} else {
			viewModel.openTrackerEntry(entry)
		}
	}

	// ---- Chips: sources, metadata, filters ----------------------------------------------------

	private fun showSourcesDialog() {
		viewLifecycleOwner.lifecycleScope.launch {
			val ctx = context ?: return@launch
			val sources = viewModel.sourcesForPicker()
			if (sources.isEmpty()) {
				Toast.makeText(ctx, R.string.ds_home_sources_none, Toast.LENGTH_SHORT).show()
				return@launch
			}
			// Real titles and icons: the internal name of an extension source is just an id
			val choices = sources.map { SourceChoice(it, it.getTitle(ctx)) }.sortedBy { it.title.lowercase() }
			val picked = config.sourceNames.toMutableSet()
			val b = DialogHomeSourcesBinding.inflate(layoutInflater)
			b.list.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(ctx)
			b.list.adapter = HomeSourceAdapter(choices, picked)
			buildAlertDialog(ctx) {
				setTitle(R.string.ds_home_sources_title)
				setView(b.root)
				setPositiveButton(R.string.done) { _, _ -> viewModel.setSources(picked) }
				setNeutralButton(R.string.ds_home_sources_all) { _, _ -> viewModel.setSources(emptySet()) }
				setNegativeButton(android.R.string.cancel, null)
			}.show()
		}
	}

	// ---- Yugen preferences ---------------------------------------------------------------------

	private fun showYugenPreferences() {
		val ctx = requireContext()
		val layoutSummary = getString(
			R.string.ds_prefs_layout_summary,
			if (config.visualTheme.name == "GETSU") config.getsuBanner.name else getString(config.banner.titleRes),
			HomeCarousel.values().count { config.shows(it) },
		)
		YugenPreferencesSheet.show(
			context = ctx,
			state = YugenPreferencesSheet.State(
				incognito = viewModel.isIncognito(),
				filterCount = config.filterCount,
				metadataName = getString(config.metadata.titleRes),
				layoutSummary = layoutSummary,
				streamingDefault = viewModel.streamingDefault(),
			),
			onIncognito = viewModel::setIncognito,
			onStreamingDefault = viewModel::setStreamingDefault,
			onFilters = ::showFiltersDialog,
			onMetadata = ::showMetadataDialog,
			// Home layout lives in Settings now, with its own preview
			onLayout = { router.openHomeLayoutSettings() },
		)
	}

	private fun showMetadataDialog() {
		val ctx = requireContext()
		val mode = config.mode
		viewLifecycleOwner.lifecycleScope.launch {
			val picked = config.sourceNames.firstOrNull()
			val pickedTitle = picked?.let { name -> viewModel.sourcesForPicker().firstOrNull { it.name == name }?.getTitle(ctx) }
			MetadataSheet.show(
				context = ctx,
				state = MetadataSheet.State(
					mode = mode,
					// TV & Movies has no AniList / MAL metadata (they only know anime): Simkl is the one tracker there
					providers = if (config.isTvMovies) {
						listOf(HomeMetadata.SIMKL)
					} else {
						HomeMetadata.values().filter { it != HomeMetadata.SOURCES && viewModel.supportsProvider(it, mode) }
					},
					provider = if (config.isTvMovies) HomeMetadata.SIMKL else viewModel.currentProvider(),
					catalogue = config.metadata == HomeMetadata.SOURCES,
					catalogueSourceTitle = pickedTitle,
					fromTracker = viewModel.isMetadataFromTracker(),
				),
				// In TV & Movies, picking Simkl only turns the source catalogue off; it must not change the anime tracker
				onProvider = { picked ->
					if (config.isTvMovies) viewModel.setSourceCatalogue(false) else viewModel.setProvider(picked)
				},
				onCatalogue = viewModel::setSourceCatalogue,
				onFromTracker = viewModel::setMetadataFromTracker,
				onPickSource = {
					startActivity(org.koitharu.kotatsu.metadata.SourceChooserActivity.pickIntent(ctx, mode))
				},
			)
		}
	}

	private fun showFiltersDialog() {
		val ctx = requireContext()
		val b = DialogHomeFiltersBinding.inflate(layoutInflater)
		val include = config.include.toMutableSet()
		val exclude = config.exclude.toMutableSet()
		b.switchNsfw.isChecked = viewModel.isNsfwMode()
		// Hentai is an adult-only genre, so its chip exists only while NSFW mode is on
		fun genresFor(nsfw: Boolean) = if (nsfw) GENRES + NSFW_GENRE else GENRES
		fun addGenreChips() {
			b.chipGenres.removeAllViews()
			genresFor(b.switchNsfw.isChecked).forEach { genre -> b.chipGenres.addView(createGenreChip(ctx, genre, include, exclude)) }
		}
		addGenreChips()
		b.switchNsfw.setOnCheckedChangeListener { _, checked ->
			if (!checked) {
				// A hidden chip must not keep filtering the feed
				include -= NSFW_GENRE
				exclude -= NSFW_GENRE
			}
			addGenreChips()
		}
		buildAlertDialog(ctx) {
			setTitle(R.string.ds_home_filters_title)
			setView(b.root)
			setPositiveButton(R.string.ds_filters_apply) { _, _ ->
				viewModel.setNsfwMode(b.switchNsfw.isChecked)
				viewModel.setFilters(include, exclude, false)
			}
			setNeutralButton(R.string.ds_filters_reset) { _, _ -> viewModel.setFilters(emptySet(), emptySet(), false) }
			setNegativeButton(android.R.string.cancel, null)
		}.show()
	}

	private fun createGenreChip(
		ctx: android.content.Context,
		genre: String,
		include: MutableSet<String>,
		exclude: MutableSet<String>,
	): Chip {
		val chip = Chip(ctx).apply { isCheckable = false }
		fun paint() {
			val (bg, fg, prefix) = when {
				genre in include -> Triple(
					com.google.android.material.R.attr.colorPrimaryContainer,
					com.google.android.material.R.attr.colorOnPrimaryContainer,
					"+ ",
				)

				genre in exclude -> Triple(
					com.google.android.material.R.attr.colorErrorContainer,
					com.google.android.material.R.attr.colorOnErrorContainer,
					"− ",
				)

				else -> Triple(
					com.google.android.material.R.attr.colorSurfaceContainerHigh,
					com.google.android.material.R.attr.colorOnSurface,
					"",
				)
			}
			chip.text = prefix + genre
			chip.chipBackgroundColor = ColorStateList.valueOf(MaterialColors.getColor(chip, bg))
			chip.setTextColor(MaterialColors.getColor(chip, fg))
		}
		chip.setOnClickListener {
			// none -> include -> exclude -> none
			when {
				genre in include -> {
					include -= genre
					exclude += genre
				}

				genre in exclude -> exclude -= genre
				else -> include += genre
			}
			paint()
		}
		paint()
		return chip
	}

	private fun bindQuickButton(
		button: ItemHomeQuickButtonBinding,
		label: Int,
		icon: Int,
		onClick: () -> Unit,
	) {
		button.quickLabel.setText(label)
		button.quickIcon.setImageResource(icon)
		button.quickRoot.setOnClickListener { onClick() }
	}

	private companion object {

		const val HERO_INTERVAL_MS = 5_000L

		/** AniList's adult-only genre, offered in the Home filters only while NSFW mode is on. */
		const val NSFW_GENRE = "Hentai"

		/** AniList's genre names; sources match them without regard to case. */
		val GENRES = listOf(
			"Action", "Adventure", "Comedy", "Drama", "Ecchi", "Fantasy", "Horror", "Mahou Shoujo", "Mecha",
			"Music", "Mystery", "Psychological", "Romance", "Sci-Fi", "Slice of Life", "Sports", "Supernatural",
			"Thriller",
		)
	}
}
