package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.URL
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * JsSandboxBridge on the device's WebView V8, driven the way android_jsc drives it: the EJS
 * solver scripts are evaluated with a console.log capture shim, and the last log line is the
 * result.
 */
@RunWith(AndroidJUnit4::class)
class JsSandboxBridgeInstrumentedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var bridge: JsSandboxBridge

    // Same shim as android_jsc._PRELUDE / _EPILOGUE: a function scope, so the isolate is reusable.
    private val prelude = "(function(){\nvar __s2aOut = '';\nvar console = { log: function () { " +
        "__s2aOut = Array.prototype.map.call(arguments, String).join(' '); }, info: function () {}, " +
        "warn: function () {}, error: function () {}, debug: function () {} };\n"
    private val epilogue = "\n;return __s2aOut;\n})()"

    @Before
    fun setUp() {
        bridge = JsSandboxBridge.get(context)
        assumeTrue("JavaScriptSandbox unsupported on this device", bridge.isAvailable())
    }

    @Test
    fun lastConsoleLogBecomesTheResult() {
        val out = bridge.evaluate(prelude + "console.log('a'); console.log(JSON.stringify({x: 1}));" + epilogue)
        assertEquals("""{"x":1}""", out)
    }

    @Test
    fun topLevelDeclarationsDoNotLeakBetweenEvaluations() {
        // EJS declares top-level bindings and the isolate is reused: the wrapper keeps them local.
        repeat(3) {
            assertEquals("1", bridge.evaluate(prelude + "const once = 1; console.log(once);" + epilogue))
        }
    }

    @Test
    fun acceptsScriptsLargerThanTheBinderLimit() {
        val filler = "// " + "x".repeat(4 * 1024 * 1024) + "\n"
        assertEquals("ok", bridge.evaluate(prelude + filler + "console.log('ok');" + epilogue))
    }

    @Test
    fun solvesARealYoutubeNChallenge() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val lib = assets.open("lib.min.js").bufferedReader().readText()
        val core = assets.open("core.min.js").bufferedReader().readText()
        val player = runCatching {
            URL("https://www.youtube.com/s/player/74edf1a3/player_ias.vflset/en_US/base.js").readText()
        }.getOrNull()
        assumeTrue("player download failed (offline?)", player != null)

        val request = JSONObject()
            .put("type", "player")
            .put("player", player)
            .put("output_preprocessed", false)
            .put(
                "requests",
                org.json.JSONArray().put(
                    JSONObject().put("type", "n").put("challenges", org.json.JSONArray().put("IlLiA21ny7gqA2m4p37")),
                ),
            )
        // The same stdin EJSBaseJCP._construct_stdin builds.
        val script = "$lib\nObject.assign(globalThis, lib);\n$core\nconsole.log(JSON.stringify(jsc($request)));"

        val out = JSONObject(bridge.evaluate(prelude + script + epilogue))

        assertEquals("result", out.getString("type"))
        val data = out.getJSONArray("responses").getJSONObject(0).getJSONObject("data")
        assertEquals("9nRTxrbM1f0yHg", data.getString("IlLiA21ny7gqA2m4p37"))
    }
}
