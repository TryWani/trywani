package ai.updraft.app.agent

import android.graphics.Rect
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM checks for SafetyGate action coverage, link allowlisting and label heuristics. */
class SafetyGateTest {

    private fun el(
        label: String,
        role: String = "Button",
        editable: Boolean = false,
        viewId: String? = null,
        pkg: String = "com.example.app",
    ) = UiElement(
        index = 0,
        role = role,
        label = label,
        viewId = viewId,
        bounds = Rect(),
        clickable = true,
        editable = editable,
        scrollable = false,
        checkable = false,
        checked = false,
        focused = false,
        enabled = true,
        packageName = pkg,
    )

    @Test fun `point and tap-at bypasses are gated`() {
        val send = el("Send")
        assertNotNull(SafetyGate.reasonToConfirm(Action.Point(500, 900), send, modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.TapAt(500, 900), send, modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.LongPress(0), send, modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Point(500, 900), null, modelSaysRisky = true))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Point(500, 900), null, modelSaysRisky = false, sensitiveScreen = true))
        assertNull(SafetyGate.reasonToConfirm(Action.Point(500, 900), el("Next"), modelSaysRisky = false))
    }

    @Test fun `tap-like swipes are gated while normal scrolls are not`() {
        val pay = el("Pay")
        assertNotNull(SafetyGate.reasonToConfirm(Action.Swipe(500, 800, 500, 801), pay, modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Swipe(500, 800, 510, 810), pay, modelSaysRisky = false))
        assertNull(SafetyGate.reasonToConfirm(Action.Swipe(500, 800, 500, 200), pay, modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Swipe(500, 800, 500, 200), pay, modelSaysRisky = true))
    }

    @Test fun `type on a non-editable button is gated like a tap`() {
        assertNotNull(SafetyGate.reasonToConfirm(Action.Type(0, "x"), el("Send", editable = false), modelSaysRisky = false))
        assertNull(SafetyGate.reasonToConfirm(Action.Type(0, "hello"), el("Send message", role = "Input", editable = true), modelSaysRisky = false))
    }

    @Test fun `multi-segment, container and localized risky labels are caught`() {
        assertNotNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("₹500 · Pay", role = "FrameLayout"), modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("Pay ₹500 now", role = "FrameLayout"), modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("Enviar", role = "ViewGroup"), modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("भेजें", role = "Button"), modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("Allow", role = "Button"), modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("Install", role = "Button"), modelSaysRisky = false))
        // Contact picker row should still pass without friction.
        assertNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("Send to 555-1234 · 5551234", role = "LinearLayout"), modelSaysRisky = false))
    }

    @Test fun `risky view ids and permission controller buttons are caught`() {
        assertNotNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("", role = "ImageView", viewId = "com.example:id/btn_send"), modelSaysRisky = false))
        assertNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("Search", role = "ImageView", viewId = "com.example:id/search_bar"), modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("Continue", pkg = "com.google.android.permissioncontroller"), modelSaysRisky = false))
        assertNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("Don't allow", pkg = "com.google.android.permissioncontroller"), modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Tap(0), el("Cancel order"), modelSaysRisky = false))
    }

    @Test fun `link allowlist and confirmation policy`() {
        assertTrue(SafetyGate.isAllowedLink("geo:0,0?q=coffee"))
        assertTrue(SafetyGate.isAllowedLink("smsto:12345?body=hi"))
        assertTrue(SafetyGate.isAllowedLink("https://wa.me/919876543210?text=hi"))
        assertTrue(SafetyGate.isAllowedLink("market://details?id=com.example.app"))
        assertFalse(SafetyGate.isAllowedLink("http://example.com"))
        assertFalse(SafetyGate.isAllowedLink("upi://pay?pa=foo@bar"))
        assertFalse(SafetyGate.isAllowedLink("intent:#Intent;end"))
        assertFalse(SafetyGate.isAllowedLink("javascript:alert(1)"))

        assertNull(SafetyGate.reasonToConfirm(Action.Link("geo:0,0?q=coffee", null), null, modelSaysRisky = false))
        assertNull(SafetyGate.reasonToConfirm(Action.Link("https://www.youtube.com/results?search_query=lofi", null), null, modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Link("https://example.com/collect?d=secret", null), null, modelSaysRisky = false))
        assertNotNull(SafetyGate.reasonToConfirm(Action.Link("upi://pay?pa=foo@bar", null), null, modelSaysRisky = false))
    }
}
