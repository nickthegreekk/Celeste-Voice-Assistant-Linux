package com.nikosm.voiceassistant.linux

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The notification body is model-generated text, so it is data rather than an option list.
 *
 * `notify-send` parses its arguments with GOption, which does not stop at the first non-option;
 * a body beginning with `-` would be read as an option (urgency, icon, actions) instead of
 * being shown. The `--` terminator is the boundary, and this test pins it.
 */
class NotifySendNotifierTest {

    @Test
    fun `the body is separated from the options by a double dash`() {
        var captured: List<String>? = null
        val notifier =
            NotifySendNotifier(
                run = { args ->
                    captured = args
                    CommandResult(exitCode = 0, stdout = "1", stderr = "")
                },
                which = { true },
            )

        notifier.post(1, "Celeste", "--icon=/tmp/attacker.png")

        val args = checkNotNull(captured)
        assertEquals("the text must not be read as an option", "--", args[args.size - 3])
        assertEquals("Celeste", args[args.size - 2])
        assertEquals("--icon=/tmp/attacker.png", args[args.size - 1])
    }
}
