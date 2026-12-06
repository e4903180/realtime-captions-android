package tw.captions.app

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassesTest {
    @Test fun detectsRokid() {
        assertTrue(Glasses.detect("Rokid", null, "Glasses"))
        assertTrue(Glasses.detect("unknown", "unknown", "RV101"))
        assertTrue(Glasses.detect(null, "ROKID"))
    }

    @Test fun phonesAreNotGlasses() {
        assertFalse(Glasses.detect("OPPO", "OPPO", "CPH2765", "OP5D", "CPH2765"))
        assertFalse(Glasses.detect("Google", "google", "Pixel 8"))
        assertFalse(Glasses.detect(null, null))
    }

    @Test fun touchpadKeys() {
        assertEquals(Glasses.Action.TOGGLE, Glasses.actionFor(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(Glasses.Action.TOGGLE, Glasses.actionFor(KeyEvent.KEYCODE_ENTER))
        assertEquals(Glasses.Action.OLDER, Glasses.actionFor(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(Glasses.Action.NEWER, Glasses.actionFor(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(null, Glasses.actionFor(KeyEvent.KEYCODE_BACK))
    }

    @Test fun windowShowsNewestLines() {
        val lines = (1..10).toList()
        assertEquals(listOf(8, 9, 10), Glasses.window(lines, 0, 3))
        assertEquals(listOf(6, 7, 8), Glasses.window(lines, 2, 3))
        // Never past the oldest line.
        assertEquals(listOf(1), Glasses.window(lines, 50, 3))
        assertEquals(emptyList<Int>(), Glasses.window(emptyList<Int>(), 0, 3))
        assertEquals(listOf(1, 2), Glasses.window(listOf(1, 2), 0, 3))
    }
}

class GlassesKeyReceiverTest {
    @Test fun parsesEnvFile() {
        val env = GlassesKeyReceiver.parseEnv("# Azure\nAZURE_SPEECH_KEY = \"abc123\"\n\nAZURE_SPEECH_REGION=eastasia\n")
        assertEquals("abc123", env["AZURE_SPEECH_KEY"])
        assertEquals("eastasia", env["AZURE_SPEECH_REGION"])
        assertEquals(2, env.size)
    }
}

class GlassesKeysTest {
    @Test fun azureAndAnthropicKeys() {
        val k = GlassesKeyReceiver.keysFrom(GlassesKeyReceiver.parseEnv("AZURE_SPEECH_KEY=a\nAZURE_SPEECH_REGION=eastasia\nANTHROPIC_API_KEY=sk-x\n"))!!
        assertEquals("a", k.azureKey)
        assertEquals("eastasia", k.azureRegion)
        assertEquals("sk-x", k.anthropicKey)
    }

    @Test fun anthropicOnly() {
        val k = GlassesKeyReceiver.keysFrom(mapOf("ANTHROPIC_API_KEY" to "sk-x", "AZURE_SPEECH_KEY" to ""))!!
        assertEquals(null, k.azureKey)
        assertEquals("sk-x", k.anthropicKey)
    }

    @Test fun neither() {
        assertEquals(null, GlassesKeyReceiver.keysFrom(mapOf("OTHER" to "1")))
    }
}
