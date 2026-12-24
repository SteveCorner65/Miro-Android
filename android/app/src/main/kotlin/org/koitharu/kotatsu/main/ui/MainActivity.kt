package org.koitharu.kotatsu.main.ui


import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.MarginLayoutParams
import android.widget.LinearLayout
import androidx.activity.viewModels
import androidx.appcompat.view.ActionMode
import org.koitharu.kotatsu.core.ui.menu.MenuPopup
import androidx.core.graphics.Insets
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS
import com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_NO_SCROLL
import com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL
import com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_SNAP
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.search.SearchView
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.browser.AdListUpdateService
import org.koitharu.kotatsu.core.exceptions.resolve.SnackbarErrorObserver
import org.koitharu.kotatsu.core.nav.router
import org.koitharu.kotatsu.core.prefs.AppSettings
import org.koitharu.kotatsu.core.ui.dialog.buildAlertDialog
import org.koitharu.kotatsu.core.prefs.NavItem
import org.koitharu.kotatsu.core.ui.BaseActivity
import org.koitharu.kotatsu.core.ui.util.FadingAppbarMediator
import org.koitharu.kotatsu.core.ui.util.StatusBarScrim
import org.koitharu.kotatsu.core.ui.widgets.SlidingBottomNavigationView
import org.koitharu.kotatsu.core.util.ext.HapticEffect
import org.koitharu.kotatsu.core.util.ext.applySystemAnimatorScale
import org.koitharu.kotatsu.core.util.ext.consume
import org.koitharu.kotatsu.core.util.ext.end
import org.koitharu.kotatsu.core.util.ext.getThemeColor
import org.koitharu.kotatsu.core.util.ext.hapticFeedback
import org.koitharu.kotatsu.core.util.ext.observe
import org.koitharu.kotatsu.home.ui.HomeFragment
import org.koitharu.kotatsu.core.util.ext.observeEvent
import org.koitharu.kotatsu.core.util.ext.printStackTraceDebug
import org.koitharu.kotatsu.core.util.ext.start
import org.koitharu.kotatsu.databinding.ActivityMainBinding
import org.koitharu.kotatsu.details.service.MangaPrefetchService
import org.koitharu.kotatsu.explore.ui.ExploreFragment
import org.koitharu.kotatsu.favourites.ui.container.FavouritesContainerFragment
import org.koitharu.kotatsu.history.ui.HistoryListFragment
import org.koitharu.kotatsu.local.ui.LocalIndexUpdateService
import org.koitharu.kotatsu.local.ui.LocalStorageCleanupWorker
import org.koitharu.kotatsu.main.ui.owners.AppBarOwner
import org.koitharu.kotatsu.main.ui.owners.BottomNavOwner
import org.koitharu.kotatsu.main.ui.owners.ListCheckpointOwner
import org.koitharu.kotatsu.main.ui.welcome.OnboardingActivity
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.remotelist.ui.MangaSearchMenuProvider
import org.koitharu.kotatsu.search.ui.suggestion.SearchSuggestionListenerImpl
import org.koitharu.kotatsu.search.ui.suggestion.SearchSuggestionMenuProvider
import org.koitharu.kotatsu.search.ui.suggestion.SearchSuggestionViewModel
import org.koitharu.kotatsu.search.ui.suggestion.adapter.SearchSuggestionAdapter
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : BaseActivity<ActivityMainBinding>(), AppBarOwner, BottomNavOwner, ListCheckpointOwner,
	View.OnClickListener,
	MainNavigationDelegate.OnFragmentChangedListener,
	View.OnLayoutChangeListener,
	SearchView.TransitionListener {

	@Inject
	lateinit var settings: AppSettings

	@Inject
	lateinit var metadataRepository: org.koitharu.kotatsu.metadata.MetadataRepository

	private lateinit var searchScopeBar: org.koitharu.kotatsu.search.ui.SearchScopeBar

	private val viewModel by viewModels<MainViewModel>()
	private val searchSuggestionViewModel by viewModels<SearchSuggestionViewModel>()
	private lateinit var navigationDelegate: MainNavigationDelegate
	private lateinit var fadingAppbarMediator: FadingAppbarMediator
	private val overflowMenuProviders = mutableListOf<OverflowMenuProviderEntry>()
	private var isSearchFullyShown = false
	private var mainFabModeKey: String? = null
	private var lastBottomInset = 0
	private val shrinkFabRunnable = Runnable { viewBinding.fab?.shrink() }
	private var navSystemBarBottom: Int = 0
	private var barBlur: BarBlur? = null
	private var defaultBottomNavBackground: android.graphics.drawable.Drawable? = null
	private var defaultBottomNavIndicator: ColorStateList? = null


	override val appBar: AppBarLayout
		get() = viewBinding.appbar

	override val bottomNav: SlidingBottomNavigationView?
		get() = viewBinding.bottomNav

	override val listCheckpointButton: View
		get() = viewBinding.buttonCheckpoint.root

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		if (!settings.isOnboardingCompleted) {
			startActivity(Intent(this, OnboardingActivity::class.java))
			finish()
			return
		}
		// Yugen and Getsu are phone-first bottom-dock systems; do not insert a side rail.
		setContentView(ActivityMainBinding.inflate(layoutInflater))
		defaultBottomNavBackground = viewBinding.bottomNav?.background?.constantState?.newDrawable()?.mutate()
		defaultBottomNavIndicator = viewBinding.bottomNav?.itemActiveIndicatorColor
		if (savedInstanceState == null) {
			UiPackSplash.show(this, settings)
		}
		setSupportActionBar(viewBinding.searchBar)
		val getsuHeader = org.koitharu.kotatsu.core.prefs.UiPackRuntime.angularNavigation
		val density = resources.displayMetrics.density
		val surface = getThemeColor(com.google.android.material.R.attr.colorSurface)
		val onSurface = getThemeColor(com.google.android.material.R.attr.colorOnSurface)
		val accent = getThemeColor(androidx.appcompat.R.attr.colorPrimary)
		val headerFill = getThemeColor(com.google.android.material.R.attr.colorSurfaceContainer)
		val border = androidx.core.graphics.ColorUtils.setAlphaComponent(if (getsuHeader) accent else onSurface, if (getsuHeader) 76 else 38)
		val radius = ((if (getsuHeader) 4 else 24) * density).toInt()
		val actions = viewBinding.libraryActions
		val dark = androidx.core.graphics.ColorUtils.calculateLuminance(surface) < .5
		val glass = !getsuHeader
		viewBinding.appbar.background = org.koitharu.kotatsu.core.ui.widgets.libraryHeaderGradient(this)
		val controlsTint = accent
		actions?.background = if (glass) {
			actions?.let { org.koitharu.kotatsu.core.ui.widgets.topControlGlass(it) } ?: org.koitharu.kotatsu.core.ui.widgets.themedGlass(this)
		} else android.graphics.drawable.GradientDrawable().apply {
				setColor(headerFill)
				cornerRadius = radius.toFloat()
				setStroke(density.toInt().coerceAtLeast(1), border)
			}
		// The expanded search toolbar is shared by Home, Explore and the library tabs.
		val field = if (glass) {
			requireNotNull(org.koitharu.kotatsu.core.ui.widgets.themedGlass(this))
		} else {
			android.graphics.drawable.GradientDrawable().apply {
				setColor(headerFill)
				cornerRadius = radius.toFloat()
				setStroke(density.toInt().coerceAtLeast(1), border)
			}
		}
		val gutter = (6 * density).toInt()
		val inset = (5 * density).toInt()
		viewBinding.searchView.toolbar.apply {
			background = android.graphics.drawable.InsetDrawable(field, gutter, inset, gutter, inset)
			navigationIcon?.mutate()?.setTint(controlsTint)
		}
		viewBinding.searchView.editText.apply {
			setHint(R.string.search)
			textSize = 16f
			setTextColor(onSurface)
			setHintTextColor(androidx.core.graphics.ColorUtils.setAlphaComponent(onSurface, 180))
			setCompoundDrawablesRelative(null, null, null, null)
			compoundDrawablePadding = 0
		}
		viewBinding.layoutSearch.setPaddingRelative((6 * density).toInt(), (6 * density).toInt(), (6 * density).toInt(), (6 * density).toInt())
		if (actions != null) {
			viewBinding.searchBar.apply {
				backgroundTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
				stateListAnimator = null
				elevation = 0f
				textView.visibility = View.INVISIBLE
			}
			viewBinding.librarySearchIcon?.imageTintList = ColorStateList.valueOf(controlsTint)
		} else viewBinding.searchBar.apply {
			background = android.graphics.drawable.GradientDrawable(
				android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
				intArrayOf(headerFill, androidx.core.graphics.ColorUtils.blendARGB(headerFill, surface, .48f)),
			).apply {
				cornerRadius = radius.toFloat()
				setStroke(density.toInt().coerceAtLeast(1), border)
			}
			elevation = 0f
			updateLayoutParams { height = (44 * density).toInt() }
		}
		listOfNotNull(viewBinding.buttonSettings, viewBinding.buttonOverflow, viewBinding.libraryDownloads).forEach { button ->
			button.cornerRadius = radius
			button.iconSize = (21 * density).toInt()
			button.iconTint = ColorStateList.valueOf(controlsTint)
			button.backgroundTintList = ColorStateList.valueOf(if (actions == null) headerFill else android.graphics.Color.TRANSPARENT)
			button.strokeColor = ColorStateList.valueOf(border)
			button.strokeWidth = if (actions == null) density.toInt().coerceAtLeast(1) else 0
		}
		if (actions != null) viewBinding.buttonOverflow.apply {
			iconSize = (22 * density).toInt()
			setIconResource(if (getsuHeader) R.drawable.ic_getsu_crest else R.drawable.ic_yugen_logo_header)
			// Miro's logo is a full-colour bitmap, not a monochrome UI glyph.
			// MaterialButton's shared iconTint turns its opaque image into a solid square.
			iconTint = if (getsuHeader) ColorStateList.valueOf(controlsTint) else null
			viewBinding.libraryBrand?.setBackgroundResource(
				if (getsuHeader || !glass) R.drawable.bg_getsu_header_mark else R.drawable.bg_yugen_frost_circle,
			)
			// The logo is the same glass as the buttons beside it: blurred when frosted, plain accent glass in solid mode
			viewBinding.libraryBrand?.let { brand ->
				if (glass) brand.background = org.koitharu.kotatsu.core.ui.widgets.topControlGlass(brand, circle = true)
					?: org.koitharu.kotatsu.core.ui.widgets.topControlTint(this@MainActivity, circle = true)
			}
		} else viewBinding.searchBar.textView.apply {
			gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
			textSize = 14f
			includeFontPadding = false
			setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
			// Tint here rather than in ic_search.xml: that drawable is shared with the epub reader's
			// search field, which is not a top-bar control and must keep its own colour.
			val topBarIconTint = ColorStateList.valueOf(controlsTint)
			TextViewCompat.setCompoundDrawableTintList(this, topBarIconTint)
			// The hint sits directly beside that icon, so it takes the same colour rather than the
			// search bar style's default, which would leave the pair mismatched.
			setHintTextColor(topBarIconTint)
			compoundDrawablePadding = resources.getDimensionPixelOffset(R.dimen.margin_small)
		}

		val updateBadge = androidx.compose.runtime.mutableStateOf(false)
		if (settings.activeStyle?.searchHeader == true) {
			val row = viewBinding.layoutSearch
			for (index in 0 until row.childCount) row.getChildAt(index).visibility = View.GONE
			row.setPadding(0, 0, 0, 0)
			viewBinding.appbar.setBackgroundColor(surface)
			val compose = androidx.compose.ui.platform.ComposeView(this)
			row.addView(compose, android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
			compose.setContent {
				org.koitharu.kotatsu.settings.compose.DropSauceTheme {
					org.koitharu.kotatsu.main.ui.topbar.MainTopBar(
						isWide = false,
						tabTitle = "",
						hasAppUpdate = updateBadge.value,
						hideSearchPill = false,
						startInset = androidx.compose.ui.unit.Dp(0f),
						endInset = androidx.compose.ui.unit.Dp(0f),
						onSettingsClick = { router.openSettings() },
						onSearchClick = { openSearch() },
						onOverflowClick = { showMainOverflowMenu(compose) },
						onSearchPillBoundsChanged = {},
					)
				}
			}
		}

		viewBinding.statusBarScrim.background = StatusBarScrim.drawable(this)

		viewBinding.fab?.setOnClickListener(this)
		viewBinding.navRail?.headerView?.findViewById<View>(R.id.railFab)?.setOnClickListener(this)
		viewBinding.bottomNav?.setOnContinueClickListener { viewModel.openLastReader() }
		viewBinding.bottomNav?.setOnContinueLongClickListener { viewModel.openLastDetails() }
		// The book button's menu holds the Manga | Novel switch for Home
		viewBinding.bottomNav?.setOnHomeModeSelectedListener { settings.homeMode = it }
		// Streaming picks Anime or TV & Movies as well as the mode itself
		viewBinding.bottomNav?.setOnStreamingKindSelectedListener { kind ->
			settings.streamingKind = kind
			settings.homeMode = org.koitharu.kotatsu.home.ui.model.HomeMode.ANIME
		}
		viewBinding.bottomNav?.setHomeMode(settings.homeMode)
		viewBinding.bottomNav?.setStreamingKind(settings.streamingKind)
		viewBinding.bottomNav?.setStreamingDefault(settings.streamingDefault)
		settings.observe(AppSettings.KEY_HOME_MODE).observe(this) {
            refreshResumeTitle()
			viewBinding.bottomNav?.setHomeMode(settings.homeMode)
		}
		settings.observe(AppSettings.KEY_STREAMING_KIND).observe(this) {
			viewBinding.bottomNav?.setStreamingKind(settings.streamingKind)
		}
		settings.observe(AppSettings.KEY_STREAMING_DEFAULT).observe(this) {
			viewBinding.bottomNav?.setStreamingDefault(settings.streamingDefault)
		}
		viewBinding.libraryDownloads?.setOnClickListener {
			router.openDownloads()
		}
		viewBinding.buttonOverflow.setOnClickListener(this::showMainOverflowMenu)
		viewBinding.buttonSettings.setOnClickListener {
			router.openSettings()
		}
		viewBinding.buttonUpdate.setOnClickListener { router.openAppUpdate(autoDownload = true) }
		viewBinding.buttonUpdateDismiss.setOnClickListener {
			viewModel.appUpdate.value?.let { settings.dismissedUpdateVersion = it.name }
			viewBinding.layoutUpdatePrompt.isVisible = false
		}
		viewBinding.buttonIncognitoDisable.setOnClickListener { viewModel.setIncognitoMode(false) }
		fadingAppbarMediator =
			FadingAppbarMediator(viewBinding.appbar, viewBinding.layoutSearch)

		navigationDelegate = MainNavigationDelegate(
			navBar = checkNotNull(bottomNav ?: viewBinding.navRail),
			fragmentManager = supportFragmentManager,
			settings = settings,
		)
		navigationDelegate.addOnFragmentChangedListener(this)
		navigationDelegate.onExploreReselected = {
			if (isSearchFullyShown) {
				viewBinding.searchView.hide()
			} else if (!viewBinding.searchView.isShowing) {
				viewBinding.searchView.show()
			}
		}
		navigationDelegate.onCreate(this, savedInstanceState)
		viewBinding.textViewTitle?.let { tv ->
			navigationDelegate.observeTitle().observe(this) { tv.text = it }
		}

		addMainOverflowMenuProvider(MainMenuProvider(viewModel))

		val exitCallback = ExitCallback(this, viewBinding.container)
		onBackPressedDispatcher.addCallback(exitCallback)
		onBackPressedDispatcher.addCallback(navigationDelegate)

		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !resources.getBoolean(R.bool.is_predictive_back_enabled)) {
			val legacySearchCallback = SearchViewLegacyBackCallback(viewBinding.searchView)
			viewBinding.searchView.addTransitionListener(legacySearchCallback)
			onBackPressedDispatcher.addCallback(legacySearchCallback)
		}

		if (savedInstanceState == null) {
			onFirstStart()
		}

		viewModel.onOpenReader.observeEvent(this, this::onOpenReader)
		viewModel.onOpenLastDetails.observeEvent(this) { router.openDetails(it) }
		viewModel.onError.observeEvent(this, SnackbarErrorObserver(viewBinding.container, null))
		viewModel.isLoading.observe(this, this::onLoadingStateChanged)
		viewModel.isResumeEnabled.observe(this, this::onResumeEnabledChanged)
		settings.observe(AppSettings.KEY_NAV_LEGACY).observe(this) { adjustFabVisibility() }
		viewModel.feedCounter.observe(this, ::onFeedCounterChanged)
		viewModel.hasExtensionUpdates.observe(this) { hasUpdates ->
			navigationDelegate.setCounter(NavItem.EXPLORE, if (hasUpdates) -1 else 0)
		}
		viewModel.appUpdate.observe(this) { update ->
			// The dot stays for as long as the update does; only the bubble honours the dismissal.
			updateBadge.value = update != null
			viewBinding.badgeSettingsUpdate.visibility = if (update != null) View.VISIBLE else View.GONE
			viewBinding.layoutUpdatePrompt.isVisible =
				update != null && update.name != settings.dismissedUpdateVersion
		}
		viewModel.isBottomNavPinned.observe(this, ::setNavbarPinned)
		searchSuggestionViewModel.isIncognitoModeEnabled.observe(this, this::onIncognitoModeChanged)
		viewBinding.bottomNav?.addOnLayoutChangeListener(this)
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			barBlur = BarBlur(viewBinding.container, viewBinding.bottomNav)
		}
		settings.observe(AppSettings.KEY_BAR_BLUR).observe(this) { onBarBlurChanged() }
		settings.observe(AppSettings.KEY_HOME_VISUAL_THEME).observe(this) { applyHomeVisualTheme() }
		applyHomeVisualTheme()
		setupContainerInsetsListener()
		viewBinding.searchView.addTransitionListener(this)
		viewBinding.searchView.addTransitionListener(exitCallback)
		observeFoldHinge()
		initSearch()
	}

	fun updateYugenCover(url: String?, visible: Boolean = true) {
		val show = visible && settings.homeVisualTheme == org.koitharu.kotatsu.home.ui.model.HomeVisualTheme.YUGEN && !url.isNullOrBlank()
		viewBinding.bottomNav?.dockCover?.value = if (show) url else null
	}

	private fun applyHomeVisualTheme() {
		val getsu = settings.homeVisualTheme == org.koitharu.kotatsu.home.ui.model.HomeVisualTheme.GETSU
		val pageSurface = getThemeColor(com.google.android.material.R.attr.colorSurface)
		viewBinding.container.setBackgroundColor(pageSurface)
		if (getsu) {
			viewBinding.bottomNav?.dockCover?.value = null
			viewBinding.fab?.backgroundTintList = android.content.res.ColorStateList.valueOf(getThemeColor(androidx.appcompat.R.attr.colorPrimary))
			val onAccent = getThemeColor(com.google.android.material.R.attr.colorOnPrimary)
			viewBinding.fab?.setTextColor(onAccent)
			viewBinding.fab?.iconTint = android.content.res.ColorStateList.valueOf(onAccent)
		} else {
			viewBinding.fab?.backgroundTintList = android.content.res.ColorStateList.valueOf(getThemeColor(androidx.appcompat.R.attr.colorPrimary))
			viewBinding.fab?.setTextColor(getThemeColor(com.google.android.material.R.attr.colorOnPrimary))
		}
		if (getsu) {
			window.statusBarColor = pageSurface
			window.navigationBarColor = pageSurface
		}
		viewBinding.bottomNav?.refreshVisualTheme()
		viewBinding.bottomNav?.apply {
			if (getsu) {
				setBackgroundColor(pageSurface)
				elevation = 0f
				itemActiveIndicatorColor = android.content.res.ColorStateList.valueOf(androidx.core.graphics.ColorUtils.setAlphaComponent(getThemeColor(androidx.appcompat.R.attr.colorPrimary), 70))
			} else {
				setBackground(defaultBottomNavBackground)
				defaultBottomNavIndicator?.let { itemActiveIndicatorColor = it }
			}
		}
	}

	override fun onRestoreInstanceState(savedInstanceState: Bundle) {
		super.onRestoreInstanceState(savedInstanceState)
		isSearchFullyShown = viewBinding.searchView.isShowing
		adjustSearchUI(viewBinding.searchView.isShowing)
		navigationDelegate.syncSelectedItem()
	}

	override fun onFragmentChanged(fragment: Fragment, fromUser: Boolean) {
		adjustFabVisibility(topFragment = fragment)
		adjustAppbar(topFragment = fragment)
		if (fromUser) {
			actionModeDelegate.finishActionMode()
			viewBinding.appbar.setExpanded(true)
		}
	}

	/**
	 * Home and Explore draw their own header, so the activity's top bar collapses while either is shown. A hidden
	 * (GONE) bar left the page below it offset by the bar's old height, so it is kept as a zero-height, invisible
	 * bar instead. Decided from the tab that is actually shown, so the two tabs handing over cannot undo each other.
	 */
	fun syncAppBarVisibility(top: Fragment? = navigationDelegate.primaryFragment, forceShow: Boolean = false) {
		val collapse = !forceShow && (top is HomeFragment || (top is ExploreFragment && settings.activeStyle?.exploreLayout != "SEARCH"))
		val appBar = viewBinding.appbar
		if (collapse) {
			if (appBar.visibility == View.INVISIBLE && appBar.layoutParams.height == 0) return
			appBar.setExpanded(true, false)
			appBar.updateLayoutParams { height = 0 }
			appBar.visibility = View.INVISIBLE
		} else {
			if (appBar.visibility == View.VISIBLE && appBar.layoutParams.height == ViewGroup.LayoutParams.WRAP_CONTENT) return
			appBar.updateLayoutParams { height = ViewGroup.LayoutParams.WRAP_CONTENT }
			appBar.visibility = View.VISIBLE
		}
	}

	/** Opens the global search; used by Explore's header search icon. */
	fun showHomeHistory() {
        navigationDelegate.showHistory()
    }

    fun openSearch() {
		if (!viewBinding.searchView.isShowing) {
			viewBinding.searchView.show()
		}
	}

	override fun onSupportNavigateUp(): Boolean {
		if (!viewBinding.searchView.isShowing) {
			viewBinding.searchView.show()
		}
		return true
	}

	override fun addMenuProvider(provider: MenuProvider, owner: LifecycleOwner, state: Lifecycle.State) {
		if (provider !is MangaSearchMenuProvider) { // do not duplicate search menu item
			addMainOverflowMenuProvider(provider, owner, state)
		}
	}

	override fun onClick(v: View) {
		when (v.id) {
			R.id.fab, R.id.railFab -> {
				v.hapticFeedback(HapticEffect.CONFIRM)
				viewModel.openLastReader()
			}
		}
	}

	private fun addMainOverflowMenuProvider(
		provider: MenuProvider,
		owner: LifecycleOwner? = null,
		state: Lifecycle.State = Lifecycle.State.CREATED,
	) {
		val entry = OverflowMenuProviderEntry(provider, owner, state)
		overflowMenuProviders += entry
		owner?.lifecycle?.addObserver(
			LifecycleEventObserver { _, event ->
				if (event == Lifecycle.Event.ON_DESTROY) {
					overflowMenuProviders -= entry
				}
			},
		)
	}

	private fun showMainOverflowMenu(anchor: View) {
		val providers = overflowMenuProviders
			.filter { it.isActive }
			.map { it.provider }
		val popup = MenuPopup(anchor)
		val menu = popup.menu
		providers.forEach { it.onCreateMenu(menu, popup.menuInflater) }
		providers.forEach { it.onPrepareMenu(menu) }
		if (!menu.hasVisibleItems()) {
			return
		}
		org.koitharu.kotatsu.home.ui.YugenPreferencesSheet.showOptions(
			context = anchor.context,
			menu = menu,
			onSelected = { item -> providers.any { it.onMenuItemSelected(item) } },
			onDismiss = { providers.forEach { it.onMenuClosed(menu) } },
		)
	}

	override fun onApplyWindowInsets(v: View, insets: WindowInsetsCompat): WindowInsetsCompat {
		val typeMask = WindowInsetsCompat.Type.systemBars()
		val barsInsets = insets.getInsets(typeMask)
		navSystemBarBottom = barsInsets.bottom
		val searchBarDefaultMargin = if (viewBinding.libraryActions != null) (10 * resources.displayMetrics.density).toInt()
			else resources.getDimensionPixelOffset(R.dimen.search_bar_margin_horizontal)
		viewBinding.layoutSearch.updateLayoutParams<MarginLayoutParams> {
			marginEnd = searchBarDefaultMargin + barsInsets.end(v)
			marginStart = if (viewBinding.navRail != null) {
				searchBarDefaultMargin
			} else {
				searchBarDefaultMargin + barsInsets.start(v)
			}
		}
		viewBinding.bottomNav?.let { bar ->
            val edgeDock = org.koitharu.kotatsu.core.prefs.UiPackRuntime.grounded && bar.isFloating
            bar.dockBottomPixels.value = if (edgeDock) barsInsets.bottom else 0
            bar.updatePadding(left = barsInsets.left, right = barsInsets.right,
                bottom = if (edgeDock) 0 else barsInsets.bottom)
        }
		viewBinding.navRail?.updateLayoutParams<MarginLayoutParams> {
			marginStart = barsInsets.start(v)
			topMargin = barsInsets.top
			bottomMargin = barsInsets.bottom
		}
		updateCheckpointMargin(barsInsets.bottom)
		// No status bar to protect when it is hidden (the inset can still be non-zero on
		// cutout devices), so the scrim would just be a stray band at the top.
		val statusBarZone = if (settings.isStatusBarHidden) {
			0
		} else {
			(barsInsets.top * StatusBarScrim.HEIGHT_FACTOR).roundToInt()
		}
		viewBinding.statusBarScrim.updateLayoutParams { height = statusBarZone }
		barBlur?.statusBarZone = statusBarZone.toFloat()
		updateContainerBottomMargin()
		return insets.consume(v, typeMask, start = viewBinding.navRail != null).also {
			handleSearchSuggestionsInsets(it)
		}
	}

	override fun onLayoutChange(
		v: View?,
		left: Int,
		top: Int,
		right: Int,
		bottom: Int,
		oldLeft: Int,
		oldTop: Int,
		oldRight: Int,
		oldBottom: Int,
	) {
		if (top != oldTop || bottom != oldBottom) {
			updateContainerBottomMargin()
			updateCheckpointMargin()
			if (settings.isNavBarPinned && !settings.isLegacyNavigationBar) {
				ViewCompat.requestApplyInsets(viewBinding.container)
			}
		}
	}

	override fun onStateChanged(
		searchView: SearchView,
		previousState: SearchView.TransitionState,
		newState: SearchView.TransitionState,
	) {
		val wasOpened = previousState >= SearchView.TransitionState.SHOWING
		val isOpened = newState >= SearchView.TransitionState.SHOWING
		if (isOpened != wasOpened) {
			adjustSearchUI(isOpened)
		}
		isSearchFullyShown = (newState == SearchView.TransitionState.SHOWN)
	}

	override fun onSupportActionModeStarted(mode: ActionMode) {
		super.onSupportActionModeStarted(mode)
		adjustFabVisibility()
		bottomNav?.hide()
		viewBinding.layoutSearch.fadeOutForActionMode()
		updateContainerBottomMargin()
	}

	override fun onSupportActionModeFinished(mode: ActionMode) {
		super.onSupportActionModeFinished(mode)
		adjustFabVisibility()
		bottomNav?.show()
		actionModeDelegate.runAfterActionModeExit {
			viewBinding.layoutSearch.fadeInAfterActionMode()
			updateContainerBottomMargin()
		}
	}

	private fun onOpenReader(manga: Manga) {
		val fab = viewBinding.fab ?: viewBinding.navRail?.headerView
		router.openReader(manga, fab)
	}

	private fun onFeedCounterChanged(counter: Int) {
		navigationDelegate.setCounter(NavItem.FEED, counter)
	}

	private fun onIncognitoModeChanged(isIncognito: Boolean) {
        refreshResumeTitle()
		var options = viewBinding.searchView.getEditText().imeOptions
		options = if (isIncognito) {
			options or EditorInfoCompat.IME_FLAG_NO_PERSONALIZED_LEARNING
		} else {
			options and EditorInfoCompat.IME_FLAG_NO_PERSONALIZED_LEARNING.inv()
		}
		viewBinding.searchView.getEditText().imeOptions = options
		viewBinding.layoutIncognito.isVisible = isIncognito
		invalidateOptionsMenu()
	}

	private fun onLoadingStateChanged(isLoading: Boolean) {
		adjustFabVisibility()
	}

	private fun refreshResumeTitle() {
        val bar = viewBinding.bottomNav ?: return
        if (!org.koitharu.kotatsu.core.prefs.UiPackRuntime.grounded || settings.isIncognitoModeEnabled) {
            bar.resumeTitle.value = null
            return
        }
        lifecycleScope.launch {
            val title = runCatching { viewModel.resumeTitle() }.getOrNull()
            if (!settings.isIncognitoModeEnabled) bar.resumeTitle.value = title
        }
    }

    override fun onResume() {
        super.onResume()
        refreshResumeTitle()
    }

    private fun onResumeEnabledChanged(isEnabled: Boolean) {
        refreshResumeTitle()
		adjustFabVisibility(isResumeEnabled = isEnabled)
	}

	private fun onFirstStart() {
		lifecycleScope.launch(Dispatchers.Main) { // not a default `Main.immediate` dispatcher
			withContext(Dispatchers.Default) {
				LocalStorageCleanupWorker.enqueue(applicationContext)
			}
			withResumed {
				try {
					MangaPrefetchService.prefetchLast(this@MainActivity)
					startService(Intent(this@MainActivity, LocalIndexUpdateService::class.java))
					if (settings.isAdBlockEnabled) {
						startService(Intent(this@MainActivity, AdListUpdateService::class.java))
					}
				} catch (e: IllegalStateException) {
					// BackgroundServiceStartNotAllowedException if AMS hasn't completed process state transition
					e.printStackTraceDebug()
				}
			}
		}
	}

	// The appbar keeps fitsSystemWindows=false on every tab: the WindowInsetHolder child provides the
	// status bar clearance. Toggling fitsSystemWindows per-tab (as Favourites used to) left AppBarLayout
	// with a stale pinned-inset region and scroll range after switching, randomly locking it expanded.
	private fun adjustAppbar(topFragment: Fragment) {
		// Explore draws its own single-row header (feed pill, search, filters, preferences), so the
		// global gear / search field / overflow row is hidden there instead of stacking a second row.
		viewBinding.libraryDownloads?.isVisible = topFragment is FavouritesContainerFragment && settings.activeStyle?.searchHeader != true
		viewBinding.layoutSearch.isVisible = topFragment !is ExploreFragment || settings.activeStyle?.exploreLayout == "SEARCH"
		syncAppBarVisibility(topFragment)
		if (topFragment is FavouritesContainerFragment) {
			fadingAppbarMediator.bind()
			topFragment.attachTabsToAppBar()
		} else {
			fadingAppbarMediator.unbind()
			val favourites = supportFragmentManager
				.findFragmentByTag(FavouritesContainerFragment::class.java.name)
			(favourites as? FavouritesContainerFragment)?.detachTabsFromAppBar()
		}
	}

	private fun adjustFabVisibility(
		isResumeEnabled: Boolean = viewModel.isResumeEnabled.value,
		topFragment: Fragment? = navigationDelegate.primaryFragment,
		isSearchOpened: Boolean = viewBinding.searchView.isShowing,
	) {
		val fragment = if (topFragment?.isAdded == true) {
			topFragment
		} else {
			navigationDelegate.primaryFragment
		}
		// When the modern floating bar is shown, the "continue reading" action lives on it as a
		// standalone circular button (handled below), so it must never appear as a FAB. In legacy
		// navigation mode — or on the tablet nav rail, which has no floating bar — it keeps the old
		// behaviour of a FAB shown only inside the history tab.
		val useFloatingContinue = viewBinding.bottomNav != null && !settings.isLegacyNavigationBar
		if (!useFloatingContinue && isResumeEnabled && !actionModeDelegate.isActionModeStarted &&
			!isSearchOpened && fragment is HistoryListFragment
		) {
			showMainFab("continue", ::configureContinueFab)
		} else {
			hideMainFab()
		}
		// The side button is also the Anime | Manga | Novel switch, which is app-wide, so it stays on every tab even when there is nothing to resume
		viewBinding.bottomNav?.setContinueVisible(useFloatingContinue)
		viewBinding.bottomNav?.setContinueEnabled(isResumeEnabled)
	}

	private fun showMainFab(
		modeKey: String,
		configure: (ExtendedFloatingActionButton) -> Unit,
	) {
		navigationDelegate.navRailHeader?.railFab?.let { railFab ->
			configure(railFab)
			railFab.isVisible = true
		}
		val fab = viewBinding.fab ?: run {
			mainFabModeKey = modeKey
			return
		}
		configure(fab)
		val isModeChanged = mainFabModeKey != modeKey
		mainFabModeKey = modeKey
		if (!fab.isVisible || isModeChanged) {
			fab.show()
			if (viewBinding.buttonCheckpoint.root.isVisible) {
				// The "where you left off" pill sits in the same band - stay icon-sized so they fit.
				fab.shrink()
			} else {
				// Show the full label, then collapse to just the icon after a short delay every time the
				// owning page is (re)opened.
				fab.extend()
				fab.removeCallbacks(shrinkFabRunnable)
				fab.postDelayed(shrinkFabRunnable, FAB_SHRINK_DELAY_MS)
			}
		}
	}

	private fun hideMainFab() {
		navigationDelegate.navRailHeader?.railFab?.isVisible = false
		mainFabModeKey = null
		val fab = viewBinding.fab ?: return
		if (fab.isVisible) {
			fab.removeCallbacks(shrinkFabRunnable)
			fab.hide()
		}
	}

	private fun configureContinueFab(fab: ExtendedFloatingActionButton) {
		fab.setText(R.string._continue)
		fab.setIconResource(R.drawable.ic_read)
		fab.isEnabled = !viewModel.isLoading.value
	}

	private fun adjustSearchUI(isOpened: Boolean) {
		// Pinned nav must stay non-scrolling after the search closes (e.g. returning from search results).
		val appBarScrollFlags = if (isOpened) {
			SCROLL_FLAG_NO_SCROLL
		} else if (settings.isNavBarPinned) {
			SCROLL_FLAG_ENTER_ALWAYS or SCROLL_FLAG_SNAP
		} else {
			SCROLL_FLAG_SCROLL or SCROLL_FLAG_ENTER_ALWAYS or SCROLL_FLAG_SNAP
		}
		viewBinding.insetsHolder.updateLayoutParams<AppBarLayout.LayoutParams> {
			scrollFlags = appBarScrollFlags
		}
		adjustFabVisibility(isSearchOpened = isOpened)
		bottomNav?.showOrHide(!isOpened)
		updateContainerBottomMargin()
	}

	private fun handleSearchSuggestionsInsets(insets: WindowInsetsCompat) {
		val typeMask = WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.systemBars()
		val barsInsets = insets.getInsets(typeMask)
		// Add a gap between the active search field and the content below it (filter chips / suggestions).
		val topGap = resources.getDimensionPixelOffset(R.dimen.list_spacing_large)
		viewBinding.recyclerViewSearch.setPadding(barsInsets.left, topGap, barsInsets.right, barsInsets.bottom)
	}

	private fun initSearch() {
		val listener = SearchSuggestionListenerImpl(
			router = router,
			searchView = viewBinding.searchView,
			viewModel = searchSuggestionViewModel,
		)
		val adapter = SearchSuggestionAdapter(listener)
		// Where a search goes (Discover | Sources, which trackers or sources) is one sheet in the search bar's menu;
		// the field's hint always names what a search will hit.
		searchScopeBar = org.koitharu.kotatsu.search.ui.SearchScopeBar(this, settings, metadataRepository)
		viewBinding.searchView.toolbar.addMenuProvider(
			SearchSuggestionMenuProvider(this, searchSuggestionViewModel, searchScopeBar::showPreferences),
		)
		viewBinding.searchView.editText.addTextChangedListener(listener)
		viewBinding.recyclerViewSearch.adapter = adapter
		viewBinding.searchView.editText.setOnEditorActionListener(listener)

		settings.observe(
			AppSettings.KEY_GLOBAL_SEARCH_TRACKERS,
			AppSettings.KEY_SEARCH_PINNED_ONLY,
			AppSettings.KEY_SEARCH_LOCAL_ONLY,
			AppSettings.KEY_HOME_MODE,
			AppSettings.KEY_HOME_PROVIDER,
			AppSettings.KEY_HOME_CATALOGUE,
			AppSettings.KEY_HOME_METADATA,
		).observe(this) {
			viewBinding.searchBar.setHint(if (settings.activeStyle?.searchHeader == true) R.string.search_manga else R.string.search)
			viewBinding.searchBar.contentDescription = searchScopeBar.hint()
		}

		viewBinding.searchView.observeState()
			.map { it >= SearchView.TransitionState.SHOWING }
			.distinctUntilChanged()
			.flatMapLatest { isShowing ->
				if (isShowing) {
					searchSuggestionViewModel.suggestion
				} else {
					emptyFlow()
				}
			}.observe(this, adapter)
		searchSuggestionViewModel.onError.observeEvent(
			this,
			SnackbarErrorObserver(viewBinding.recyclerViewSearch, null),
		)
	}

	private fun setNavbarPinned(isPinned: Boolean) {
		val bottomNavBar = viewBinding.bottomNav
		bottomNavBar?.isPinned = isPinned
		for (view in viewBinding.appbar.children) {
			val lp = view.layoutParams as? AppBarLayout.LayoutParams ?: continue
			val scrollFlags = if (isPinned) {
				lp.scrollFlags and SCROLL_FLAG_SCROLL.inv()
			} else {
				lp.scrollFlags or SCROLL_FLAG_SCROLL
			}
			if (scrollFlags != lp.scrollFlags) {
				lp.scrollFlags = scrollFlags
				view.layoutParams = lp
			}
		}
		updateContainerBottomMargin()
		// Re-dispatch window insets so child fragments update their RecyclerView bottom padding.
		ViewCompat.requestApplyInsets(viewBinding.container)
	}

	private fun setupContainerInsetsListener() {
		// When the nav bar is pinned, augment the bottom system-bar inset dispatched to child
		// fragments by the pill's visual height. Fragment RecyclerViews apply this as bottom
		// padding, so the last row can always be scrolled fully into view above the bar — without
		// adding a container margin that would break the edge-to-edge look of the gesture area.
		ViewCompat.setOnApplyWindowInsetsListener(viewBinding.container) { _, windowInsets ->
			val extraBottom = if (settings.isNavBarPinned && !settings.isLegacyNavigationBar) {
				((viewBinding.bottomNav?.height ?: 0) - navSystemBarBottom).coerceAtLeast(0)
			} else {
				0
			}
			if (extraBottom == 0) {
				windowInsets
			} else {
				val type = WindowInsetsCompat.Type.systemBars()
				val current = windowInsets.getInsets(type)
				WindowInsetsCompat.Builder(windowInsets)
					.setInsets(
						type,
						Insets.of(current.left, current.top, current.right, current.bottom + extraBottom),
					)
					.build()
			}
		}
	}

	/**
	 * Lifts the "jump back" pill clear of the floating navigation bar. Anchoring it to the bar
	 * instead only centred it on the bar's top edge, leaving half the pill hidden behind it.
	 */
	private fun updateCheckpointMargin(bottomInset: Int = lastBottomInset) {
		lastBottomInset = bottomInset
		val gap = resources.getDimensionPixelOffset(R.dimen.margin_small)
		val navHeight = viewBinding.bottomNav?.let { it.height - it.paddingBottom } ?: 0
		viewBinding.buttonCheckpoint.root.updateLayoutParams<MarginLayoutParams> {
			bottomMargin = bottomInset + navHeight + gap
		}
	}

	private fun onBarBlurChanged() {
		val blur = barBlur
		blur?.isEnabled = settings.isBarBlurEnabled
		// The blur brings its own status bar fade; the plain scrim is the fallback.
		viewBinding.statusBarScrim.isVisible = blur?.isEnabled != true
	}

	private fun updateContainerBottomMargin() {
		// The bottom navigation bar is a floating pill. Content fills the full height *behind* it
		// so the bar looks floating — the container never gets a bottom margin for the nav bar.
		// Extra scrollable space when pinned is handled by augmenting window insets dispatched to
		// child fragments (see the container insets listener set up in onCreate).
		with(viewBinding.container) {
			val params = layoutParams as MarginLayoutParams
			if (params.bottomMargin != 0) {
				params.bottomMargin = 0
				layoutParams = params
			}
		}
	}

	private fun View.fadeOutForActionMode() {
		animate().cancel()
		isInvisible = false
		animate()
			.alpha(0f)
			.setDuration(ACTION_MODE_TOP_BAR_FADE_DURATION_MS)
			.applySystemAnimatorScale(context)
			.withEndAction {
				isInvisible = true
				alpha = 0f
			}
			.start()
	}

	private fun View.fadeInAfterActionMode() {
		animate().cancel()
		val targetAlpha = fadingAppbarMediator.targetAlpha
		alpha = 0f
		isInvisible = false
		animate()
			.alpha(targetAlpha)
			.setDuration(ACTION_MODE_TOP_BAR_FADE_DURATION_MS)
			.applySystemAnimatorScale(context)
			.withEndAction {
				alpha = targetAlpha
			}
			.start()
	}

	private fun observeFoldHinge() {
		val spacer = viewBinding.foldHingeSpacer ?: return
		lifecycleScope.launch {
			WindowInfoTracker.getOrCreate(this@MainActivity)
				.windowLayoutInfo(this@MainActivity)
				.collect { layoutInfo ->
					val hingeWidth = layoutInfo.displayFeatures
						.filterIsInstance<FoldingFeature>()
						.firstOrNull { it.isSeparating && it.orientation == FoldingFeature.Orientation.VERTICAL }
						?.bounds
						?.width()
						?: 0
					spacer.isVisible = hingeWidth > 0
					spacer.updateLayoutParams<LinearLayout.LayoutParams> {
						width = hingeWidth
					}
				}
		}
	}

	private fun SearchView.observeState() = callbackFlow {
		val listener = SearchView.TransitionListener { _, _, state ->
			trySendBlocking(state)
		}
		addTransitionListener(listener)
		awaitClose { removeTransitionListener(listener) }
	}

	private companion object {

		private const val FAB_SHRINK_DELAY_MS = 1500L
		private const val ACTION_MODE_TOP_BAR_FADE_DURATION_MS = 150L
	}
}

private data class OverflowMenuProviderEntry(
	val provider: MenuProvider,
	val owner: LifecycleOwner?,
	val minState: Lifecycle.State,
) {

	val isActive: Boolean
		get() = owner?.lifecycle?.currentState?.isAtLeast(minState) ?: true
}
