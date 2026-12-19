package io.github.realkhfan.onda.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Tests run on Java's regex, which lets a bare "}" pass; Android's (ICU) refuses it and the class that holds it can't load
 * (0.42.0 crashed at start on `\{[^}]*}`). So every pattern in the phone's code is read here and held to ICU's rules for braces.
 */
class AndroidRegexTest {
    private fun sources(): File = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    // shortcut: only literals given to Regex(…) / Pattern.compile(…); a pattern built from pieces or .toRegex() isn't read
    private val call = Regex("(?:Regex\\(\\s*|Pattern\\.compile\\(\\s*)(\"\"\"(.*?)\"\"\"|\"((?:[^\"\\\\]|\\\\.)*)\")", RegexOption.DOT_MATCHES_ALL)

    private fun patterns(): List<Pair<String, String>> = sources().walk().filter { it.extension == "kt" }.flatMap { f ->
        call.findAll(f.readText()).map { m ->
            f.name to m.groupValues[2].ifEmpty { m.groupValues[3].replace("\\\\", "\u0000").replace("\\\"", "\"").replace("\\$", "$").replace("\u0000", "\\") }
        }
    }.toList()

    /** Braces Android refuses: "}" with no count before it, "{" that starts no count, either inside [ ] unescaped. */
    private fun problems(p: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        var inClass = false
        while (i < p.length) {
            val c = p[i]
            when {
                c == '\\' -> {
                    i += if (i + 2 < p.length && p[i + 1] in "pPxN" && p[i + 2] == '{') p.indexOf('}', i).let { if (it < 0) p.length else it - i + 1 } else 2
                    continue
                }
                inClass && c == ']' -> inClass = false
                !inClass && c == '[' -> { inClass = true; if (p.getOrNull(i + 1) == '^') i++; if (p.getOrNull(i + 1) == ']') i++ }
                c == '{' && inClass -> out += "unescaped { inside [ ] at $i"
                c == '}' -> out += "bare } at $i"
                c == '{' -> {
                    val count = Regex("""\{\d+(,\d*)?\}""").matchAt(p, i)
                    if (count == null) out += "{ that starts no count at $i" else i = count.range.last
                }
            }
            i++
        }
        return out
    }

    @Test fun theCheckCatchesWhatAndroidRefuses() {
        assertTrue(problems("""\{[^}]*}""").isNotEmpty())
        assertTrue(problems("""a{b""").isNotEmpty())
        assertEquals(emptyList<String>(), problems("""\{[^\}]*\}"""))
        assertEquals(emptyList<String>(), problems("""^\d{1,3}[\s._-]+\p{L}\[.*?]x{2,}"""))
    }

    @Test fun everyPatternInThePhonesCodeLoadsOnAndroid() {
        val all = patterns()
        assertTrue("found only ${all.size} patterns: the scan is broken", all.size >= 30)
        val bad = all.mapNotNull { (file, p) -> problems(p).takeIf { it.isNotEmpty() }?.let { "$file: $p → $it" } }
        assertEquals(emptyList<String>(), bad)
    }
}
