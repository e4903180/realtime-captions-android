package tw.captions.app

import android.os.Build
import android.view.KeyEvent

/**
 * 眼鏡模式 (ADR-050): smart glasses that run Android apps on the glasses themselves (Rokid
 * Glasses, YodaOS-Sprite). They have no touch screen, only a touchpad on the arm that sends key
 * events, so the phone screen's buttons cannot be pressed there.
 */
object Glasses {

    /** True on Rokid glasses. */
    val isGlasses: Boolean by lazy {
        detect(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.DEVICE, Build.PRODUCT)
    }

    /** Any build field naming Rokid, or the RV101 model number. */
    fun detect(vararg fields: String?): Boolean = fields.any { f ->
        val s = f?.lowercase() ?: return@any false
        "rokid" in s || s.startsWith("rv1")
    }

    /** What a touchpad or remote key does on the glasses screen. */
    enum class Action { TOGGLE, OLDER, NEWER }

    /** Touchpad taps and swipes arrive as D-pad, Enter or media keys, depending on the firmware. */
    fun actionFor(keyCode: Int): Action? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK -> Action.TOGGLE
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> Action.OLDER
        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_MEDIA_NEXT -> Action.NEWER
        else -> null
    }

    /**
     * Which finished lines to show: the [count] lines ending [scrollBack] lines before the newest.
     * [scrollBack] is clamped so it never scrolls past the oldest line.
     */
    fun <T> window(lines: List<T>, scrollBack: Int, count: Int): List<T> {
        val back = scrollBack.coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        val end = lines.size - back
        return lines.subList((end - count).coerceAtLeast(0), end)
    }
}
