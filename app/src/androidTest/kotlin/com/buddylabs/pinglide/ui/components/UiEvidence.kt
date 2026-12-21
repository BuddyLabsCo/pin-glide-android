package com.buddylabs.pinglide.ui.components

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal fun uiEvidenceEnabled(): Boolean {
    val arguments = InstrumentationRegistry.getArguments()
    return arguments.getString("uiEvidence") == "true" ||
        arguments.getString("consentEvidence") == "true"
}

internal fun captureUiEvidence(filename: String) {
    if (!uiEvidenceEnabled()) return
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val directory = checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
    val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
    File(directory, filename).outputStream().use {
        check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
    }
}

internal fun captureSettledUiEvidence(filename: String, root: SemanticsNodeInteraction) {
    if (!uiEvidenceEnabled()) return
    root.captureToImage()
    InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
    captureUiEvidence(filename)
}

internal fun ComposeContentTestRule.assertSingleNativeToast(expected: String, trigger: () -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val automation = instrumentation.uiAutomation
    val packageName = instrumentation.targetContext.packageName
    val toasts = ConcurrentLinkedQueue<List<String>>()
    automation.setOnAccessibilityEventListener { event ->
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
            event.className?.toString() == "android.widget.Toast" &&
            event.packageName?.toString() == packageName
        ) {
            toasts.add(event.text.map(CharSequence::toString))
        }
    }
    try {
        trigger()
        waitUntil(5_000) { toasts.isNotEmpty() }
        // Observe the native Toast through its display interval to catch duplicate feedback.
        SystemClock.sleep(3000)
        assertEquals(1, toasts.size)
        assertTrue("Expected $expected in native Toast: $toasts", expected in toasts.single())
    } finally {
        automation.setOnAccessibilityEventListener(null)
    }
}
