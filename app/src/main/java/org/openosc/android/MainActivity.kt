package org.openosc.android

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.openosc.android.ui.AppRoot
import org.openosc.android.ui.OpenOscTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A scope on the bench should not go dark mid-measurement.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            OpenOscTheme {
                AppRoot(vm)
            }
        }
        if (savedInstanceState == null) handleIntent(intent)
        addOnPictureInPictureModeChangedListener { info -> vm.setPip(info.isInPictureInPictureMode) }
        lifecycleScope.launch { vm.pipRequests.collect { enterPip() } }
        // The first long measurement asks once for notifications, so its progress shows with the screen off.
        lifecycleScope.launch {
            MeasurementService.status.collect { text -> if (text != null) askNotificationsOnce() }
        }
    }

    private var askedNotifications = false

    private fun askNotificationsOnce() {
        if (askedNotifications || android.os.Build.VERSION.SDK_INT < 33) return
        askedNotifications = true
        val perm = android.Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(perm), 7032)
    }

    /** A small floating window with the reading or the trace, over a datasheet or schematic. */
    private fun enterPip() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        try {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
        } catch (_: IllegalStateException) {
            // PiP disabled for this app in the system settings.
        }
    }

    /** Volume keys and Bluetooth shutter remotes as hands-free buttons (when enabled). */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if ((code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) && vm.volumeKeysActive()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) vm.onVolumeKey(code == KeyEvent.KEYCODE_VOLUME_UP)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** Reached only by keys that no text field or focused button used. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val plain = !event.isAltPressed && !event.isMetaPressed
        // Holding a key repeats the time base and V/div steps, not run/stop or single.
        val repeats = keyCode in setOf(
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_ADD,
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
        )
        if (plain && (event.repeatCount == 0 || repeats) && vm.onKeyboard(keyCode, event.isCtrlPressed)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        for ((group, keys) in KEYBOARD_SHORTCUTS) {
            data += KeyboardShortcutGroup(group, keys.map { KeyboardShortcutInfo(it.label, it.key, if (it.ctrl) KeyEvent.META_CTRL_ON else 0) })
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (vm.floatOnLeave()) enterPip()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Plugging in the meter (USB_DEVICE_ATTACHED) connects straight away. */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val c = vm.connection.value
        if (c is Connection.Connected || c is Connection.Connecting) return
        // A meter that keeps restarting would be reconnected (and restarted) over and over.
        if (!vm.autoConnectAllowed()) {
            vm.appendLog(". not connecting by itself: the meter dropped the link twice right after connecting")
            return
        }
        vm.connectUsb()
    }
}
