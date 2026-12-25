package com.buddylabs.pinglide.smoke

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.LocalServerSocket
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.StringRes
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.MainActivity
import com.buddylabs.pinglide.ui.onboarding.LoginViewModel
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal class SmokeSenderUi(private val compose: ComposeTestRule, private val app: Context) {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    fun launch() {
        app.startActivity(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    suspend fun advanceToLogin() {
        click(R.string.start_setup)
        click(R.string.setup_open_application_settings)
        clickSettingsAction("Permissions")
        clickSettingsAction("SMS")
        clickSettingsAction("Allow")
        withTimeout(20_000) {
            while (app.checkSelfPermission(Manifest.permission.RECEIVE_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                delay(200)
            }
        }
        val automation = instrumentation.uiAutomation
        repeat(3) {
            if (automation.rootInActiveWindow?.packageName?.toString() != app.packageName) {
                automation.executeShellCommand("input keyevent KEYCODE_BACK").close()
                delay(400)
            }
        }
        click(R.string.setup_next)
        click(R.string.setup_next)
    }

    private suspend fun clickSettingsAction(label: String) {
        val automation = instrumentation.uiAutomation
        withTimeout(20_000) {
            while (true) {
                val root = automation.rootInActiveWindow
                if (root?.packageName?.toString() in setOf(
                        "com.android.settings",
                        "com.google.android.permissioncontroller",
                        "com.android.permissioncontroller"
                    )
                ) {
                    val option = root?.findAccessibilityNodeInfosByText(label)
                        ?.firstOrNull { it.text?.toString() == label && it.isEnabled }
                    val action = generateSequence(option) {
                        it.parent
                    }.firstOrNull { it.isClickable }
                    if (action?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                }
                delay(200)
            }
        }
    }

    suspend fun signIn() = click(R.string.setup_account_sign_in)

    fun loginState() = compose.runOnIdle {
        val activity = ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().single()
        ViewModelProvider(activity)[LoginViewModel::class.java].state
    }

    suspend fun awaitFirstDevice() {
        label(R.string.setup_first_device_title).assertIsDisplayed()
        label(R.string.pairing_scan_title).assertIsEnabled()
    }

    suspend fun pair(runId: String, qr: String, alias: String) {
        stageCameraImage(runId, qr)
        click(R.string.pairing_scan_title)
        grant(Manifest.permission.CAMERA, "While using the app")
        label(R.string.pairing_consent_title, timeout = 45_000).assertIsDisplayed()
        compose.onNodeWithContentDescription(app.getString(R.string.home_alias_label))
            .performScrollTo().performTextReplacement(alias)
        click(R.string.pairing_confirm_first)
        label(R.string.pairing_success, timeout = 60_000).assertIsDisplayed()
    }

    private suspend fun stageCameraImage(runId: String, qr: String) = withContext(Dispatchers.IO) {
        val side = 960
        val qrSide = 360
        // The portrait imagefile feed crops the right side of the source frame.
        val left = 32
        val top = (side - qrSide) / 2
        val code = QRCodeWriter().encode(qr, BarcodeFormat.QR_CODE, qrSide, qrSide)
        val pixels = IntArray(side * side) { Color.WHITE }
        for (y in 0 until qrSide) {
            for (x in 0 until qrSide) {
                if (code[x, y]) pixels[(y + top) * side + x + left] = Color.BLACK
            }
        }
        val image = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        val png = ByteArrayOutputStream()
        try {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, png))
        } finally {
            image.recycle()
        }
        LocalServerSocket("sender-smoke-$runId").use { server ->
            val listenerPoll = StructPollfd().apply {
                fd = server.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            check(Os.poll(arrayOf(listenerPoll), 30_000) == 1) { "Smoke QR connection timed out" }
            server.accept().use { socket ->
                // ADB forwards connections as shell, or root after an explicit adb root.
                check(socket.peerCredentials.uid in setOf(0, 2000))
                socket.soTimeout = 10_000
                val output = DataOutputStream(socket.outputStream)
                output.writeInt(png.size())
                png.writeTo(output)
                output.flush()
                check(socket.inputStream.read() == 1) { "Smoke QR staging was not acknowledged" }
            }
        }
    }

    private suspend fun grant(permission: String, buttonText: String) {
        val automation = instrumentation.uiAutomation
        withTimeout(20_000) {
            while (app.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                val root = automation.rootInActiveWindow
                val controller = root?.packageName?.toString()
                if (controller == "com.google.android.permissioncontroller" ||
                    controller == "com.android.permissioncontroller"
                ) {
                    root.findAccessibilityNodeInfosByText(buttonText)
                        .singleOrNull { it.text?.toString() == buttonText && it.isClickable }
                        ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                delay(200)
            }
        }
    }

    private suspend fun click(@StringRes id: Int) {
        val node = label(id)
        if (!node.isDisplayed()) node.performScrollTo()
        node.assertIsDisplayed().assertIsEnabled().performClick()
    }

    private suspend fun label(
        @StringRes id: Int,
        timeout: Long = 25_000
    ): SemanticsNodeInteraction {
        val text = app.getString(id)
        withTimeout(timeout) {
            while (compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty()) delay(200)
        }
        return compose.onNodeWithText(text)
    }
}
