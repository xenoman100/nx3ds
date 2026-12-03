// Copyright 2023-2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.activities

import android.Manifest.permission
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.R
import org.citra.citra_emu.camera.StillImageCameraHelper.onFilePickerResult
import org.citra.citra_emu.contracts.OpenFileResultContract
import org.citra.citra_emu.databinding.ActivityEmulationBinding
import org.citra.citra_emu.dialogs.NetPlayDialog
import org.citra.citra_emu.display.ScreenAdjustmentUtil
import org.citra.citra_emu.display.SecondaryDisplay
import org.citra.citra_emu.features.input.GamepadEventHandler
import org.citra.citra_emu.features.input.GamepadHelper
import org.citra.citra_emu.features.input.Input
import org.citra.citra_emu.features.settings.model.BooleanSetting
import org.citra.citra_emu.features.settings.model.CitraSettings
import org.citra.citra_emu.features.settings.model.GraphicsAPI
import org.citra.citra_emu.features.settings.model.IntSetting
import org.citra.citra_emu.features.settings.model.InputMappingSetting
import org.citra.citra_emu.features.settings.model.TextureFilter
import org.citra.citra_emu.features.settings.utils.SettingsFile
import org.citra.citra_emu.fragments.EmulationFragment
import org.citra.citra_emu.fragments.MessageDialogFragment
import org.citra.citra_emu.model.Game
import org.citra.citra_emu.ui.main.MainActivity
import org.citra.citra_emu.utils.BuildUtil
import org.citra.citra_emu.utils.CitraDirectoryUtils
import org.citra.citra_emu.utils.DirectoryInitialization
import org.citra.citra_emu.utils.EmulationLifecycleUtil
import org.citra.citra_emu.utils.EmulationMenuSettings
import org.citra.citra_emu.utils.FileBrowserHelper
import org.citra.citra_emu.utils.GameHelper
import org.citra.citra_emu.utils.Log
import org.citra.citra_emu.overlay.DpadChatOverlayView
import org.citra.citra_emu.utils.NetPlayManager
import org.citra.citra_emu.utils.PermissionsHandler
import org.citra.citra_emu.utils.RefreshRateUtil
import org.citra.citra_emu.utils.ThemeUtil
import org.citra.citra_emu.viewmodel.EmulationViewModel

class EmulationActivity : AppCompatActivity() {
    var isActivityRecreated = false
    val emulationViewModel: EmulationViewModel by viewModels()
    private lateinit var binding: ActivityEmulationBinding
    private lateinit var screenAdjustmentUtil: ScreenAdjustmentUtil
    private lateinit var gamepadEventHandler: GamepadEventHandler
    lateinit var secondaryDisplayManager: SecondaryDisplay

    private val onShutdown = Runnable {
        if (intent.getBooleanExtra("launchedFromShortcut", false)) {
            finishAffinity()
        } else {
            this.finish()
        }
    }

    private val emulationFragment: EmulationFragment
        get() {
            val navHostFragment =
                supportFragmentManager.findFragmentById(R.id.fragment_container) as NavHostFragment
            return navHostFragment.getChildFragmentManager().fragments.last() as EmulationFragment
        }

    private var isRotationBlocked: Boolean = true
    private var isEmulationRunning: Boolean = false
    private var isEmulationReady: Boolean = false
    private var chatOverlayView: DpadChatOverlayView? = null
    private val chatMappedKeysDown = mutableSetOf<Pair<Int, Int>>()

    private data class ChatAxisState(
        var openMapping: Input?,
        var closeMapping: Input?,
        var openActive: Boolean = false,
        var closeActive: Boolean = false,
        var openNeedsNeutral: Boolean = true,
        var closeNeedsNeutral: Boolean = true,
        var openConsumed: Boolean = false,
        var closeConsumed: Boolean = false
    )

    private val chatAxisStates = mutableMapOf<Int, ChatAxisState>()
    private var inputDeviceListenerRegistered = false
    private var chatOverlayListener: ((String, String) -> Unit)? = null

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = Unit

        override fun onInputDeviceRemoved(deviceId: Int) {
            resetChatInputDevice(deviceId)
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            resetChatInputDevice(deviceId)
        }
    }

    private fun resetChatInputDevice(deviceId: Int) {
        chatAxisStates.remove(deviceId)
        chatMappedKeysDown.removeAll { it.first == deviceId }
    }

    private fun ensureUserDirectoryReady(): Boolean {
        if (DirectoryInitialization.areCitraDirectoriesReady()) return true
        CitraDirectoryUtils.attemptAutomaticUpdateDirectory() // Lime3DS -> Azahar
        if (CitraDirectoryUtils.needToUpdateManually()) return false
        if (!PermissionsHandler.hasWriteAccess(applicationContext)) return false
        return DirectoryInitialization.start() ==
            DirectoryInitialization.DirectoryInitializationState.CITRA_DIRECTORIES_INITIALIZED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)

        RefreshRateUtil.enforceRefreshRate(this, sixtyHz = true)

        ThemeUtil.setTheme(this)

        if (!ensureUserDirectoryReady()) {
            super.onCreate(null) // null: don't restore fragments into an activity we're killing
            secondaryDisplayManager = SecondaryDisplay(this)
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            finish()
            return
        }

        screenAdjustmentUtil = ScreenAdjustmentUtil(this, windowManager)

        // Block orientation until emulation is ready to prevent unneccesary
        // surface recreation until the renderer is ready.
        isRotationBlocked = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED

        super.onCreate(savedInstanceState)

        isActivityRecreated = savedInstanceState != null
        if (!isActivityRecreated) processGame = null

        processGame = processGame ?: GameHelper.getGameFromIntent(this, intent)
        val game = processGame

        loadGameSettings(game)

        secondaryDisplayManager = SecondaryDisplay(this)
        secondaryDisplayManager.updateDisplay()

        NativeLibrary.initMultiplayer()

        binding = ActivityEmulationBinding.inflate(layoutInflater)
        gamepadEventHandler = GamepadEventHandler(screenAdjustmentUtil, this)
        setContentView(binding.root)
        val overlay = DpadChatOverlayView(this)
        chatOverlayView = overlay
        addContentView(overlay, android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT
        ))
        val chatListener: (String, String) -> Unit = { sender, msg ->
            overlay.onChatReceived(sender, msg)
        }
        chatOverlayListener = chatListener
        NetPlayManager.overlayChatListener = chatListener

        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.fragment_container) as NavHostFragment
        val navController = navHostFragment.navController
        navController.setGraph(R.navigation.emulation_navigation, intent.extras)

        // Set these options now so that the SurfaceView the game renders into is the right size.
        enableFullscreenImmersive()

        // Override Citra core INI with the one set by our in game menu
        val displayRotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display.rotation
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        NativeLibrary.swapScreens(
            EmulationMenuSettings.swapScreens,
            displayRotation
        )

        EmulationLifecycleUtil.addShutdownHook(onShutdown)

        isEmulationRunning = true
        instance = this

        applyOrientationSettings() // Check for orientation settings at startup

        // TODO: all 3dsx homebrew will have titleId = 0, so make this use something different
        if (game != null && game.titleId != 0L) NativeLibrary.playTimeManagerStart(game.titleId)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val launchUri = GameHelper.getLaunchUri(intent)
        if (launchUri != null && launchUri != Uri.EMPTY &&
            launchUri == GameHelper.getLaunchUri(this.intent)
        ) {
            Log.info("[EmulationActivity] Ignoring relaunch of the running game")
            return
        }
        setIntent(intent)

        NativeLibrary.stopEmulation()
        NativeLibrary.playTimeManagerStop()

        isEmulationReady = false
        isRotationBlocked = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        emulationViewModel.setEmulationStarted(false)

        processGame = GameHelper.getGameFromIntent(this, intent)
        val game = processGame
        loadGameSettings(game)

        if (game != null && game.titleId != 0L) {
            NativeLibrary.playTimeManagerStart(game.titleId)
        }

        enableFullscreenImmersive()

        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.fragment_container) as NavHostFragment
        navHostFragment.navController.navigate(
            R.id.emulationFragment,
            intent.extras,
            NavOptions.Builder().setPopUpTo(R.id.emulationFragment, true).build()
        )
        isEmulationRunning = true
        instance = this
    }

    private fun loadGameSettings(game: Game?) {
        if (!CitraSettings.defaultsSynced) {
            CitraSettings.syncDefaultsToNative()
            NativeLibrary.reloadSettings()
        }

        // load global settings from file if this is a fresh launch from a launcher
        if (CitraSettings.activeSettings.getAllGlobal().isEmpty()) {
            SettingsFile.loadGlobalSettings(CitraSettings.activeSettings)
        }
        val gameId = if (game == null ||
            game.titleId == 0L
        ) {
            null
        } else {
            String.format("%016X", game.titleId)
        }

        // if activeSettings already matches our current game, skip this
        if (CitraSettings.activeSettings.gameId != gameId) {
            CitraSettings.activeSettings.changeToGlobalContext()
            GamepadHelper.migrateGamepadSharedPrefsToActiveSettings()
            if (gameId != null) {
                CitraSettings.activeSettings.gameId = gameId
                SettingsFile.loadCustomSettings(
                    CitraSettings.activeSettings,
                    gameId
                )
            }
        }

        if (CitraSettings.activeSettings.get(IntSetting.GRAPHICS_API) == GraphicsAPI.VULKAN.int &&
            CitraSettings.activeSettings.get(IntSetting.TEXTURE_FILTER) == TextureFilter.ANIME4K.int
        ) {
            if (CitraSettings.activeSettings.hasOverride(IntSetting.GRAPHICS_API)) {
                // in this case vulkan is a per-app override, so update the per-app setting
                // which will happen because the settings context is per-app at this point.
                CitraSettings.activeSettings.setBySettingsContext(
                    IntSetting.TEXTURE_FILTER,
                    TextureFilter.NOFILTER.int
                )
            } else {
                // otherwise write global if texture filter is global, override if override
                CitraSettings.activeSettings.setByCurrentState(
                    IntSetting.TEXTURE_FILTER,
                    TextureFilter.NOFILTER.int
                )
            }
            SettingsFile.saveSetting(IntSetting.TEXTURE_FILTER, CitraSettings.activeSettings)
            NativeLibrary.reloadSettings()
            showAnime4kDialog()
        }
    }

    // On some devices, the system bars will not disappear on first boot or after some
    // rotations. Here we set full screen immersive repeatedly in onResume and in
    // onWindowFocusChanged to prevent the unwanted status bar state.
    override fun onResume() {
        enableFullscreenImmersive()
        if (isEmulationReady) {
            // If emulation is ready then unblock rotation
            isRotationBlocked = false
            applyOrientationSettings()
            emulationViewModel.setEmulationStarted(true)
        } else {
            if (!isRotationBlocked) {
                applyOrientationSettings()
            }
        }
        super.onResume()
        registerChatInputDeviceListener()
    }

    private fun registerChatInputDeviceListener() {
        if (inputDeviceListenerRegistered) return

        val inputManager = getSystemService(InputManager::class.java) ?: return
        inputManager.registerInputDeviceListener(
            inputDeviceListener,
            Handler(Looper.getMainLooper())
        )
        inputDeviceListenerRegistered = true
    }

    private fun unregisterChatInputDeviceListener() {
        if (!inputDeviceListenerRegistered) return

        getSystemService(InputManager::class.java)
            ?.unregisterInputDeviceListener(inputDeviceListener)
        inputDeviceListenerRegistered = false
    }

    override fun onStop() {
        secondaryDisplayManager.releasePresentation()
        super.onStop()
    }

    override fun onPause() {
        unregisterChatInputDeviceListener()
        if (::gamepadEventHandler.isInitialized) {
            gamepadEventHandler.reset()
        }
        chatMappedKeysDown.clear()
        chatAxisStates.clear()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) {
            if (::gamepadEventHandler.isInitialized) {
                gamepadEventHandler.reset()
            }
            chatMappedKeysDown.clear()
            chatAxisStates.clear()
        }
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableFullscreenImmersive()
        }
    }

    public override fun onRestart() {
        super.onRestart()
        secondaryDisplayManager.updateDisplay()
        NativeLibrary.reloadCameraDevices()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("isEmulationRunning", isEmulationRunning)
        outState.putBoolean("isEmulationReady", isEmulationReady)
        outState.putBoolean("isRotationBlocked", isRotationBlocked)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        isEmulationRunning = savedInstanceState.getBoolean("isEmulationRunning", false)
        isEmulationReady = savedInstanceState.getBoolean("isEmulationReady", false)
        isRotationBlocked = savedInstanceState.getBoolean("isRotationBlocked", isRotationBlocked)
    }

    override fun onDestroy() {
        unregisterChatInputDeviceListener()
        chatAxisStates.clear()
        chatMappedKeysDown.clear()

        chatOverlayListener?.let { listener ->
            if (NetPlayManager.overlayChatListener === listener) {
                NetPlayManager.overlayChatListener = null
            }
        }
        chatOverlayListener = null

        EmulationLifecycleUtil.removeHook(onShutdown)
        NativeLibrary.playTimeManagerStop()
        isEmulationRunning = false
        instance = null
        secondaryDisplayManager.releasePresentation()
        secondaryDisplayManager.releaseVD()

        if (isFinishing) {
            CitraSettings.activeSettings.changeToGlobalContext()
            processGame = null
            NativeLibrary.stopEmulation()
        }

        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        when (requestCode) {
            NativeLibrary.REQUEST_CODE_NATIVE_CAMERA -> {
                if (grantResults[0] != PackageManager.PERMISSION_GRANTED &&
                    shouldShowRequestPermissionRationale(permission.CAMERA)
                ) {
                    MessageDialogFragment.newInstance(
                        R.string.camera,
                        R.string.camera_permission_needed
                    ).show(supportFragmentManager, MessageDialogFragment.TAG)
                }
                NativeLibrary.cameraPermissionResult(
                    grantResults[0] == PackageManager.PERMISSION_GRANTED
                )
            }

            NativeLibrary.REQUEST_CODE_NATIVE_MIC -> {
                if (grantResults[0] != PackageManager.PERMISSION_GRANTED &&
                    shouldShowRequestPermissionRationale(permission.RECORD_AUDIO)
                ) {
                    MessageDialogFragment.newInstance(
                        R.string.microphone,
                        R.string.microphone_permission_needed
                    ).show(supportFragmentManager, MessageDialogFragment.TAG)
                }
                NativeLibrary.micPermissionResult(
                    grantResults[0] == PackageManager.PERMISSION_GRANTED
                )
            }

            else -> super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
    }

    fun onEmulationStarted() {
        emulationViewModel.setEmulationStarted(true)
        isEmulationReady = true
        if (isRotationBlocked) {
            isRotationBlocked = false
            applyOrientationSettings()
        }
        Toast.makeText(
            applicationContext,
            getString(R.string.emulation_menu_help),
            Toast.LENGTH_LONG
        ).show()
    }

    fun displayMultiplayerDialog() {
        val dialog = NetPlayDialog(this)
        dialog.show()
    }

    fun addNetPlayMessages(type: Int, msg: String) {
        NetPlayManager.addNetPlayMessage(type, msg)
    }

    private fun enableFullscreenImmersive() {
        val attributes = window.attributes

        attributes.layoutInDisplayCutoutMode =
            if (CitraSettings.activeSettings.get(BooleanSetting.EXPAND_TO_CUTOUT_AREA)) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }

        window.attributes = attributes

        WindowCompat.setDecorFitsSystemWindows(window, false)

        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    fun applyOrientationSettings() {
        requestedOrientation = CitraSettings.activeSettings.get(IntSetting.ORIENTATION_OPTION)
    }

    private fun handleChatMappingKeyEvent(event: KeyEvent): Boolean {
        val keyCode = if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            event.scanCode
        } else {
            event.keyCode
        }
        if (keyCode <= 0) return false

        val keyIdentity = event.deviceId to keyCode

        if (event.action == KeyEvent.ACTION_UP &&
            chatMappedKeysDown.remove(keyIdentity)
        ) {
            return true
        }

        if (event.action != KeyEvent.ACTION_DOWN) return false

        if (event.repeatCount > 0) {
            return keyIdentity in chatMappedKeysDown
        }

        val openKey = CitraSettings.activeSettings
            .get(InputMappingSetting.CHAT_OPEN)?.key
        val closeKey = CitraSettings.activeSettings
            .get(InputMappingSetting.CHAT_CLOSE)?.key

        val matchesOpen = openKey != null && openKey == keyCode
        val matchesClose = closeKey != null && closeKey == keyCode

        // A duplicated assignment is ambiguous, so leave it to normal input.
        if (matchesOpen == matchesClose) return false

        val overlay = chatOverlayView ?: return false

        // Only claim the button when it can actually change chat state.
        if (matchesOpen && overlay.isDrawerOpen) return false
        if (matchesClose && !overlay.isDrawerOpen) return false

        chatMappedKeysDown.add(keyIdentity)

        if (matchesOpen) {
            overlay.openDrawer()
        } else {
            overlay.closeDrawer()
        }
        return true
    }

    private fun handleChatMappingMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            resetChatInputDevice(event.deviceId)
            return false
        }

        val device = event.device ?: return false
        val settings = CitraSettings.activeSettings
        val openMapping = settings.get(InputMappingSetting.CHAT_OPEN) ?: Input()
        val closeMapping = settings.get(InputMappingSetting.CHAT_CLOSE) ?: Input()

        val openAxis = openMapping.axis
        val closeAxis = closeMapping.axis
        val openDirection = openMapping.direction ?: 0
        val closeDirection = closeMapping.direction ?: 0

        val openValue = openAxis?.takeIf { axis ->
            device.motionRanges.any { it.axis == axis }
        }?.let { axis ->
            GamepadHelper.scaleAxis(device, axis, event.getAxisValue(axis))
        }

        val closeValue = closeAxis?.takeIf { axis ->
            device.motionRanges.any { it.axis == axis }
        }?.let { axis ->
            GamepadHelper.scaleAxis(device, axis, event.getAxisValue(axis))
        }

        val openActiveNow = openValue != null && openDirection != 0 &&
            openValue * openDirection >= (openMapping.threshold ?: 0.5f)
        val closeActiveNow = closeValue != null && closeDirection != 0 &&
            closeValue * closeDirection >= (closeMapping.threshold ?: 0.5f)

        var state = chatAxisStates[event.deviceId]
        if (state == null ||
            state.openMapping != openMapping ||
            state.closeMapping != closeMapping
        ) {
            state = ChatAxisState(
                openMapping = openMapping,
                closeMapping = closeMapping,
                openActive = openActiveNow,
                closeActive = closeActiveNow,
                openNeedsNeutral = openActiveNow,
                closeNeedsNeutral = closeActiveNow
            )
            chatAxisStates[event.deviceId] = state
        }

        if (state.openNeedsNeutral && !openActiveNow) {
            state.openNeedsNeutral = false
        }
        if (state.closeNeedsNeutral && !closeActiveNow) {
            state.closeNeedsNeutral = false
        }

        // Release the consumed state only after the axis returns to neutral.
        if (!openActiveNow) state.openConsumed = false
        if (!closeActiveNow) state.closeConsumed = false

        val openPressed = openActiveNow &&
            !state.openActive && !state.openNeedsNeutral
        val closePressed = closeActiveNow &&
            !state.closeActive && !state.closeNeedsNeutral

        state.openActive = openActiveNow
        state.closeActive = closeActiveNow

        val duplicateAxisMapping = openAxis != null &&
            openAxis == closeAxis && openDirection == closeDirection

        if (duplicateAxisMapping) return false

        val overlay = chatOverlayView ?: return false

        if (openPressed && !overlay.isDrawerOpen) {
            overlay.openDrawer()
            state.openConsumed = true
        } else if (closePressed && overlay.isDrawerOpen) {
            overlay.closeDrawer()
            state.closeConsumed = true
        }

        return (openActiveNow && state.openConsumed) ||
            (closeActiveNow && state.closeConsumed)
    }

    // Gets button presses
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // TODO: Move this check into native code - prevents crash if input pressed before starting emulation
        if (!NativeLibrary.isRunning()) {
            return false
        }

        if (handleChatMappingKeyEvent(event)) return true

        if (chatOverlayView?.isDrawerOpen == true) {
            if (chatOverlayView?.handleKeyEvent(event) == true) return true

            // Keep D-pad navigation and chat UI actions in the Android view hierarchy.
            // Other controller buttons remain available to normal gameplay mappings.
            val chatUiKey = event.keyCode in setOf(
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_BUTTON_A,
                KeyEvent.KEYCODE_BUTTON_START,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER
            )
            if (chatUiKey) return super.dispatchKeyEvent(event)

            return when (event.action) {
                KeyEvent.ACTION_DOWN -> gamepadEventHandler.handleKeyPress(event)
                KeyEvent.ACTION_UP -> gamepadEventHandler.handleKeyRelease(event)
                else -> super.dispatchKeyEvent(event)
            }
        }

        if (emulationFragment.isDrawerOpen()) {
            return super.dispatchKeyEvent(event)
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                // On some devices, the back gesture / button press is not intercepted by androidx
                // and fails to open the emulation menu. So we're stuck running deprecated code to
                // cover for either a fault on androidx's side or in OEM skins (MIUI at least)

                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    // If the hotkey is pressed, we don't want to open the drawer
                    if (!gamepadEventHandler.hotkeyIsPressed) {
                        onBackPressed()
                        return true
                    }
                }
                return gamepadEventHandler.handleKeyPress(event)
            }

            KeyEvent.ACTION_UP -> {
                return gamepadEventHandler.handleKeyRelease(event)
            }

            else -> {
                return false
            }
        }
    }

    private fun onAmiiboSelected(selectedFile: String) {
        val success = NativeLibrary.loadAmiibo(selectedFile)
        if (!success) {
            Log.error("[EmulationActivity] Failed to load Amiibo file: $selectedFile")
            MessageDialogFragment.newInstance(
                R.string.amiibo_load_error,
                R.string.amiibo_load_error_message
            ).show(supportFragmentManager, MessageDialogFragment.TAG)
        }
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        // TODO: Move this check into native code - prevents crash if input pressed before starting emulation
        if (!NativeLibrary.isRunning() ||
            (event.source and InputDevice.SOURCE_CLASS_JOYSTICK == 0)
        ) {
            return super.dispatchGenericMotionEvent(event)
        }

        if (handleChatMappingMotionEvent(event)) return true

        if (emulationFragment.isDrawerOpen() || chatOverlayView?.isDrawerOpen == true) {
            return super.dispatchGenericMotionEvent(event)
        }

        return gamepadEventHandler.handleMotionEvent(event)
    }

    fun showAnime4kDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.incompatible_texture_filter)
            .setMessage(R.string.incompatible_texture_filter_description)
            .setPositiveButton(android.R.string.ok, null)
            .setCancelable(false)
            .show()
    }

    val openAmiiboFileLauncher =
        registerForActivityResult(OpenFileResultContract()) { result: Intent? ->
            if (result == null) return@registerForActivityResult
            val selectedFiles = FileBrowserHelper.getSelectedFiles(
                result,
                applicationContext,
                listOf<String>("bin")
            ) ?: return@registerForActivityResult
            if (BuildUtil.isGooglePlayBuild) {
                onAmiiboSelected(selectedFiles[0])
            } else {
                val fileUri = selectedFiles[0].toUri()
                val nativePath = "!" + NativeLibrary.getNativePath(fileUri)
                onAmiiboSelected(nativePath)
            }
        }

    val openImageLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { result: Uri? ->
            if (result == null) {
                return@registerForActivityResult
            }

            onFilePickerResult(result.toString())
        }

    companion object {
        private var instance: EmulationActivity? = null
        var processGame: Game? = null
        fun isRunning(): Boolean = instance?.isEmulationRunning ?: false
    }
}
