package com.buddylabs.pinglide.smoke

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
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
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.MainActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import kotlinx.coroutines.delay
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
        click(R.string.setup_allow_sms)
        grant(Manifest.permission.RECEIVE_SMS, "Allow")
        click(R.string.setup_next)
    }

    suspend fun signIn() = click(R.string.setup_account_sign_in)

    suspend fun awaitFirstDevice() {
        label(R.string.setup_first_device_title).assertIsDisplayed()
        label(R.string.pairing_scan_title).assertIsEnabled()
    }

    suspend fun pair(qr: String, alias: String) {
        stageCameraImage(qr)
        click(R.string.pairing_scan_title)
        grant(Manifest.permission.CAMERA, "While using the app")
        label(R.string.pairing_consent_title, timeout = 45_000).assertIsDisplayed()
        compose.onNodeWithContentDescription(app.getString(R.string.home_alias_label))
            .performScrollTo().performTextReplacement(alias)
        click(R.string.pairing_confirm_first)
        label(R.string.pairing_success, timeout = 60_000).assertIsDisplayed()
    }

    private suspend fun stageCameraImage(qr: String) {
        val frame = File(app.cacheDir, "sender-smoke-qr.png")
        val ready = File(app.cacheDir, "sender-smoke-camera-ready")
        val draft = File.createTempFile("sender-smoke-", ".png", app.cacheDir)
        try {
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
            try {
                draft.outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                image.recycle()
            }
            check(draft.renameTo(frame))
            withTimeout(30_000) { while (!ready.isFile) delay(200) }
        } finally {
            draft.delete()
            frame.delete()
            ready.delete()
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
