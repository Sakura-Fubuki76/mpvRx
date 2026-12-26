/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.rememberNavBackStack
import app.gyrolet.mpvrx.preferences.AppearancePreferences
import app.gyrolet.mpvrx.preferences.BrowserPreferences
import app.gyrolet.mpvrx.preferences.GesturePreferences
import app.gyrolet.mpvrx.preferences.preference.collectAsState
import app.gyrolet.mpvrx.presentation.Screen
import app.gyrolet.mpvrx.presentation.components.ProvideLiquidGlassBackdrop
import app.gyrolet.mpvrx.presentation.components.captureLiquidGlassBackdrop
import app.gyrolet.mpvrx.presentation.components.rememberLiquidGlassBackdrop
import app.gyrolet.mpvrx.ui.browser.LocalNavigationBarHeight
import app.gyrolet.mpvrx.ui.browser.MainScreen
import app.gyrolet.mpvrx.ui.browser.NavigationBarState
import app.gyrolet.mpvrx.ui.browser.recentlyplayed.RecentlyPlayedScreen
import app.gyrolet.mpvrx.ui.browser.states.PlayStoreWelcomeDialog
import app.gyrolet.mpvrx.ui.remote.RemotePairingPrompt
import app.gyrolet.mpvrx.ui.theme.AppMotion
import app.gyrolet.mpvrx.utils.enableEdgeToEdgeCompat
import app.gyrolet.mpvrx.ui.theme.AppWallpaperHost
import app.gyrolet.mpvrx.ui.theme.DarkMode
import app.gyrolet.mpvrx.ui.theme.MpvrxTheme
import app.gyrolet.mpvrx.ui.theme.rememberThemeTransitionState
import app.gyrolet.mpvrx.ui.tv.TvSafeArea
import app.gyrolet.mpvrx.ui.tv.startForResultOrToast
import app.gyrolet.mpvrx.ui.update.UpdateSheet
import app.gyrolet.mpvrx.ui.update.UpdateUiState
import app.gyrolet.mpvrx.ui.update.UpdateViewModel
import app.gyrolet.mpvrx.ui.utils.LocalBackStack
import app.gyrolet.mpvrx.ui.utils.LocalRootBackStack
import app.gyrolet.mpvrx.ui.utils.ScreenNavDisplay
import app.gyrolet.mpvrx.ui.utils.popSafely
import app.gyrolet.mpvrx.utils.device.DeviceFormFactor
import app.gyrolet.mpvrx.utils.device.VulkanCapabilities
import app.gyrolet.mpvrx.utils.device.appUiScaleOverrideConfiguration
import app.gyrolet.mpvrx.utils.logging.Log
import app.gyrolet.mpvrx.utils.permission.PermissionRecovery
import app.gyrolet.mpvrx.utils.permission.PermissionUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import app.gyrolet.mpvrx.presentation.components.AppAlertDialog as AlertDialog
import app.gyrolet.mpvrx.presentation.components.AppDialogTextButton as TextButton
import app.gyrolet.mpvrx.ui.components.AppToast as Toast

private const val RENDERER_NOTICE_PREFERENCES = "renderer_build_notice"
private const val NON_VULKAN_NOTICE_SHOWN = "non_vulkan_notice_shown"

/**
 * Main entry point for the application
 */
open class MainActivity : AppCompatActivity() {
  private val appearancePreferences by inject<AppearancePreferences>()
  private val browserPreferences by inject<BrowserPreferences>()
  private val gesturePreferences by inject<GesturePreferences>()
  private var appliedEdgeToEdgeDarkMode: Boolean? = null
  private var openUpdateSheet by mutableStateOf(false)
  private var mediaDiscoveryJob: Job? = null
  private var lastExitBackPressAt = 0L

  /**
   * Registered before setContent, so it only receives Back once no screen, rail, sheet or
   * navigation entry wants it, which is exactly when Android would leave the app.
   */
  private val tvExitBackCallback =
    object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        val now = SystemClock.elapsedRealtime()
        val confirmed = lastExitBackPressAt != 0L && now - lastExitBackPressAt <= TV_EXIT_BACK_WINDOW_MS
        if (gesturePreferences.confirmBackToExit.get() && !confirmed) {
          lastExitBackPressAt = now
          Toast.makeText(this@MainActivity, R.string.toast_press_back_again_to_exit, Toast.LENGTH_SHORT).show()
          return
        }
        lastExitBackPressAt = 0L
        // Hand the press back to Android so the usual exit (or move to background) still happens.
        isEnabled = false
        onBackPressedDispatcher.onBackPressed()
        isEnabled = true
      }
    }

  // Register the ActivityResultLauncher at class level
  private val mediaAccessLauncher =
    registerForActivityResult(
      ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
      PermissionUtils.handleMediaAccessResult(result.resultCode)
    }

  // Re-asks for revoked runtime grants; the outcome is read back on the next resume.
  private val runtimePermissionLauncher =
    registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

  @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
  override fun startActivityForResult(
    intent: Intent,
    requestCode: Int,
    options: Bundle?,
  ) =
    startForResultOrToast(intent, requestCode) { target -> super.startActivityForResult(target, requestCode, options) }

  override fun onCreate(savedInstanceState: Bundle?) {
    // Match REX Player's splash handoff: use only Android's system SplashScreen and hand
    // directly into the real UI. Do not draw a second Compose logo/title layer afterwards.
    installSplashScreen()
    super.onCreate(savedInstanceState)
    openUpdateSheet = intent.getBooleanExtra("open_update_sheet", false)
    intent.removeExtra("open_update_sheet")

    if (DeviceFormFactor.isTelevision(this)) {
      requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
      onBackPressedDispatcher.addCallback(this, tvExitBackCallback)
    }

    PermissionUtils.setMediaAccessLauncher(mediaAccessLauncher)

    applyEdgeToEdge(
      isDarkMode =
        resolveIsDarkMode(
          darkMode = appearancePreferences.darkMode.get(),
          isSystemInDarkTheme = isSystemInDarkThemeFromResources(),
        ),
    )

    setContent {
      // Set up theme and edge-to-edge display
      val dark by appearancePreferences.darkMode.collectAsState()
      val rendererNoticePreferences =
        remember { getSharedPreferences(RENDERER_NOTICE_PREFERENCES, MODE_PRIVATE) }
      var showRendererBuildNotice by remember {
        mutableStateOf(
          !BuildConfig.MPV_SUPPORTS_VULKAN &&
            !rendererNoticePreferences.getBoolean(NON_VULKAN_NOTICE_SHOWN, false),
        )
      }
      var deviceSupportsVulkan by remember { mutableStateOf<Boolean?>(null) }
      LaunchedEffect(showRendererBuildNotice) {
        if (showRendererBuildNotice && deviceSupportsVulkan == null) {
          deviceSupportsVulkan = kotlinx.coroutines.withContext(Dispatchers.IO) {
            VulkanCapabilities.isDeviceSupported(applicationContext)
          }
        }
      }

      val isSystemInDarkTheme = isSystemInDarkTheme()
      val isDarkMode =
        remember(dark, isSystemInDarkTheme) {
          dark == DarkMode.Dark || (dark == DarkMode.System && isSystemInDarkTheme)
        }
      val themeTransitionState = rememberThemeTransitionState()

      LaunchedEffect(isDarkMode) {
        if (themeTransitionState.isAnimating) {
          snapshotFlow {
            themeTransitionState.animationProgress.value to themeTransitionState.isAnimating
          }.first { (progress, isAnimating) ->
            !isAnimating || progress >= SYSTEM_BAR_THEME_SWITCH_PROGRESS
          }
        }
        applyEdgeToEdge(isDarkMode)
      }

      // Saved autoConnect settings apply independently of tab visibility, once per cold process.
      LaunchedEffect(Unit) {
        (application as? App)?.autoConnectNetworksOnce()
      }

      MpvrxTheme(transitionState = themeTransitionState) {
        AppWallpaperHost {
          Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Transparent,
          ) {
            Navigator()
          }
          RemotePairingPrompt()
          if (showRendererBuildNotice && deviceSupportsVulkan != null) {
            val acknowledgeNotice = {
              rendererNoticePreferences.edit().putBoolean(NON_VULKAN_NOTICE_SHOWN, true).apply()
              showRendererBuildNotice = false
            }
            AlertDialog(
              onDismissRequest = acknowledgeNotice,
              title = { Text(getString(R.string.renderer_build_notice_title)) },
              text = {
                Text(
                  getString(
                    if (deviceSupportsVulkan == true) {
                      R.string.renderer_build_notice_supported_device
                    } else {
                      R.string.renderer_build_notice_unsupported_device
                    },
                  ),
                )
              },
              confirmButton = {
                TextButton(onClick = acknowledgeNotice) {
                  Text(getString(R.string.generic_ok))
                }
              },
            )
          }
        }
      }
    }
  }

  override fun attachBaseContext(newBase: android.content.Context?) {
    if (newBase == null) {
      super.attachBaseContext(null)
      return
    }

    // An override configuration is re-merged by the framework on every configuration change.
    // createConfigurationContext() is not, so rotation would drop the scale on devices that
    // handle the rotation themselves instead of recreating the activity.
    applyOverrideConfiguration(appUiScaleOverrideConfiguration(newBase, appearancePreferences.appUiScale.get()))
    super.attachBaseContext(newBase)
  }

  override fun onResume() {
    super.onResume()
    PermissionRecovery.requestRevoked(this, runtimePermissionLauncher)
    refreshLauncherIcon()
    mediaDiscoveryJob?.cancel()
    mediaDiscoveryJob =
      lifecycleScope.launch(Dispatchers.IO) {
        // Let the cached browser draw first. A second bounded pass catches extraction that was
        // still finishing when the user switched back; there is no continuous storage polling.
        delay(350L)
        app.gyrolet.mpvrx.utils.storage.UnindexedVideoDiscovery
          .refresh(applicationContext)
        delay(2_000L)
        app.gyrolet.mpvrx.utils.storage.UnindexedVideoDiscovery
          .refresh(applicationContext)
      }
  }

  override fun onPause() {
    mediaDiscoveryJob?.cancel()
    mediaDiscoveryJob = null
    super.onPause()
  }

  override fun onStop() {
    super.onStop()
  }

  override fun onDestroy() {
    try {
      super.onDestroy()
    } catch (e: Exception) {
      Log.e("MainActivity", "Error during onDestroy", e)
    }
  }

  private fun resolveIsDarkMode(
    darkMode: DarkMode,
    isSystemInDarkTheme: Boolean,
  ): Boolean = darkMode == DarkMode.Dark || (darkMode == DarkMode.System && isSystemInDarkTheme)

  private fun isSystemInDarkThemeFromResources(): Boolean =
    (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

  private fun applyEdgeToEdge(isDarkMode: Boolean) {
    if (appliedEdgeToEdgeDarkMode == isDarkMode) return

    // Fully transparent so the wallpaper is visible behind the status/navigation bars.
    enableEdgeToEdgeCompat(isDarkMode)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      // Keep the three-button navigation bar transparent so the app background
      // and progressive navigation backdrop extend seamlessly behind the buttons,
      // matching gesture navigation. Icon contrast is handled by
      // enableEdgeToEdgeCompat(isDarkMode).
      window.isNavigationBarContrastEnforced = false
    }
    // enableEdgeToEdge selects the supported cutout mode for this Android version.
    // Overriding it with SHORT_EDGES conflicts with Android 15's edge-to-edge policy.
    appliedEdgeToEdgeDarkMode = isDarkMode
  }

  private companion object {
    const val SYSTEM_BAR_THEME_SWITCH_PROGRESS = 0.55f
    const val TV_EXIT_BACK_WINDOW_MS = 2_000L

    // Per process: alias states only change through LauncherIconManager or the repair receiver.
    val launcherIconsReconciled =
      java.util.concurrent.atomic
        .AtomicBoolean(false)
  }

  /**
   * Repairing launcher aliases reads the state of every alias, one PackageManager binder call each,
   * so it runs once per process off the main thread instead of on every return to the browser.
   */
  private fun refreshLauncherIcon() {
    if (!launcherIconsReconciled.compareAndSet(false, true)) {
      app.gyrolet.mpvrx.ui.preferences.LauncherIconManager
        .refreshTaskIcon(this)
      return
    }
    lifecycleScope.launch {
      kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
          app.gyrolet.mpvrx.ui.preferences.LauncherIconManager
            .reconcile(applicationContext)
        }.onFailure { Log.w("LauncherIcon", "Unable to reconcile launcher aliases", it) }
      }
      app.gyrolet.mpvrx.ui.preferences.LauncherIconManager
        .refreshTaskIcon(this@MainActivity)
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    if (intent.getBooleanExtra("open_update_sheet", false)) {
      openUpdateSheet = true
      intent.removeExtra("open_update_sheet")
    }
  }

  /** Navigator that handles screen transitions and provides shared states. */
  @Composable
  fun Navigator() {
    val backstack = rememberNavBackStack(MainScreen)

    @Suppress("UNCHECKED_CAST")
    val typedBackstack = backstack as NavBackStack<Screen>

    val context = LocalContext.current
    val currentVersion = BuildConfig.VERSION_NAME.substringBefore('-')

    // Conditionally initialize update feature based on build config
    val updateViewModel: UpdateViewModel? =
      if (BuildConfig.ENABLE_UPDATE_FEATURE) {
        viewModel(context as ComponentActivity)
      } else {
        null
      }

    val fallbackUpdateState = remember { MutableStateFlow(UpdateUiState()) }
    val updateState by (updateViewModel?.uiState ?: fallbackUpdateState).collectAsState()
    if (updateViewModel != null) {
      val usesCiUpdates by updateViewModel.usesCiUpdates.collectAsState()
      LaunchedEffect(updateViewModel, usesCiUpdates) {
        if (usesCiUpdates) {
          this@MainActivity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            updateViewModel.watchCiUpdates()
          }
        }
      }
    }
    LaunchedEffect(openUpdateSheet, updateViewModel) {
      if (openUpdateSheet && updateViewModel != null) {
        updateViewModel.showPendingUpdate()
        openUpdateSheet = false
      }
    }
    // Provide both LocalBackStack and the LazyList/Grid states to all screens
    CompositionLocalProvider(
      LocalBackStack provides typedBackstack,
      LocalRootBackStack provides typedBackstack,
    ) {
      val hasNavEntries = typedBackstack.isNotEmpty()

      LaunchedEffect(hasNavEntries) {
        if (!hasNavEntries) {
          typedBackstack.add(MainScreen)
        }
      }

      if (hasNavEntries) {
        Box(modifier = Modifier.fillMaxSize()) {
          val density = LocalDensity.current
          val isMainScreen = typedBackstack.lastOrNull() == MainScreen

          CompositionLocalProvider(
            LocalNavigationBarHeight provides NavigationBarState.bottomOverlayClearance,
          ) {
            ScreenNavDisplay(
              modifier = Modifier.fillMaxSize(),
              backStack = typedBackstack,
              opaqueFrom = app.gyrolet.mpvrx.ui.preferences.PreferencesScreen,
              tvSafeArea = true,
              bottomOverlayClearance = 0.dp,
              bottomOverlayExempt = setOf(MainScreen, RecentlyPlayedScreen),
              onBack = {
                if (typedBackstack.size <= 1 || !typedBackstack.popSafely()) {
                  this@MainActivity.finish()
                }
              },
            )
          }

          // Soft readability gradient behind the 3-button navigation bar on sub-screens
          // (MainScreen already renders ProgressiveNavigationBackdrop behind the pill navbar).
          val tappableBottomPx = WindowInsets.tappableElement.getBottom(density)
          if (!isMainScreen && tappableBottomPx > 0) {
            val scrimColor = MaterialTheme.colorScheme.background
            val navBarHeightDp = with(density) { tappableBottomPx.toDp() }
            Box(
              modifier =
                Modifier
                  .align(Alignment.BottomCenter)
                  .fillMaxWidth()
                  .height(navBarHeightDp + 36.dp)
                  .background(
                    Brush.verticalGradient(
                      0f to Color.Transparent,
                      0.50f to scrimColor.copy(alpha = 0.28f),
                      1f to scrimColor.copy(alpha = 0.65f),
                    ),
                  ),
            )
          }
        }
      }

      if (BuildConfig.IS_PLAY_STORE_BUILD) {
        val onboardingCompleted by browserPreferences.onboardingCompleted.collectAsState()
        // Only show the welcome when setup finishes during this navigation session.
        var showWelcomeAfterSetup by rememberSaveable { mutableStateOf(!onboardingCompleted) }
        if (onboardingCompleted && showWelcomeAfterSetup && typedBackstack.lastOrNull() == MainScreen) {
          PlayStoreWelcomeDialog(onDismiss = { showWelcomeAfterSetup = false })
        }
      }

      // One call site preserves sheet state across loading, selection, errors and completion.
      if (BuildConfig.ENABLE_UPDATE_FEATURE && updateViewModel != null && updateState.visible) {
        UpdateSheet(
          state = updateState,
          currentVersion = currentVersion,
          onDismiss = updateViewModel::dismiss,
          onDownload = updateViewModel::downloadUpdate,
          onCancelDownload = updateViewModel::cancelDownload,
          onInstall = updateViewModel::installUpdate,
          onIgnore = updateViewModel::ignoreVersion,
          onRetryCheck = updateViewModel::retryCheck,
        )
      }
    }
  }
}
