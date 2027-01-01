package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Enforces localization invariants for Expressive UI:
 * 1. No raw CJK string literals in Expressive UI Kotlin sources outside the string table files and explicit allowlist.
 * 2. Exact key, non-empty value, and format-placeholder parity between English and Simplified Chinese expressive_strings.xml.
 * 3. Every upstream Telegram string key referenced by Expressive UI exists in both values/strings.xml and values-zh-rCN/strings.xml
 *    with compatible format placeholders.
 */
class ExpressiveLocalizationTest {

    private val repoRoot: File by lazy {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (!File(dir, "TMessagesProj_App").isDirectory) {
            dir = dir.parentFile ?: break
        }
        assertTrue("Could not locate repository root from ${System.getProperty("user.dir")}", File(dir, "TMessagesProj_App").isDirectory)
        dir
    }

    private val expressiveSrcDir: File get() = File(repoRoot, "TMessagesProj_App/src/main/java/org/telegram/ui/expressive")
    private val exEnXml: File get() = File(repoRoot, "TMessagesProj_App/src/main/res/values/expressive_strings.xml")
    private val exZhXml: File get() = File(repoRoot, "TMessagesProj_App/src/main/res/values-zh-rCN/expressive_strings.xml")
    private val upstreamEnXml: File get() = File(repoRoot, "TMessagesProj/src/main/res/values/strings.xml")
    private val upstreamZhXml: File get() = File(repoRoot, "TMessagesProj/src/main/res/values-zh-rCN/strings.xml")

    private val stringTableFiles = setOf(
        "ExpressiveStringsTable.kt",
        "ExpressiveStringsAuth.kt",
        "ExpressiveStringsChat.kt",
        "ExpressiveStringsCommon.kt",
        "ExpressiveStringsDialogs.kt",
        "ExpressiveStringsGroup.kt",
        "ExpressiveStringsMedia.kt",
        "ExpressiveStringsProfile.kt",
        "ExpressiveStringsSettings.kt",
    )

    /** Explicit allowlist for native language autonyms that must remain readable in every locale. */
    private val allowlist: Set<Pair<String, String>> = setOf(
        "ExpressiveLanguageSettings.kt" to "简体中文",
    )

    private val cjkRegex = Regex("[\\u4E00-\\u9FFF\\u3400-\\u4DBF]")
    private val placeholderRegex = Regex("%(?:(\\d+)\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?[a-zA-Z]")

    @Test
    fun noUnallowlistedCjkStringLiteralsInExpressiveUi() {
        val violations = mutableListOf<String>()
        val ktFiles = expressiveSrcDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()
        assertTrue("Expected Expressive Kotlin files under $expressiveSrcDir", ktFiles.size > 100)

        for (file in ktFiles) {
            val rel = file.relativeTo(expressiveSrcDir).path
            if (rel in stringTableFiles) continue
            val content = file.readText(Charsets.UTF_8)
            for ((line, text) in scanCjkStringLiterals(content)) {
                if ((rel to text) !in allowlist) {
                    violations += "$rel:$line: \"$text\""
                }
            }
        }

        assertTrue(
            "Found ${violations.size} unallowlisted CJK string literal(s) in Expressive UI:\n" +
                violations.take(30).joinToString("\n"),
            violations.isEmpty()
        )
    }

    @Test
    fun stringTableFilesOnlyUseCjkInHelperFallbacks() {
        val helperCallRegex = Regex("""\b(?:exs|exf|exp)\s*\(""")
        val violations = mutableListOf<String>()
        for (name in stringTableFiles) {
            val file = File(expressiveSrcDir, name)
            assertTrue("Missing string table file $name", file.isFile)
            file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) return@forEachIndexed
                if (cjkRegex.containsMatchIn(line) && !helperCallRegex.containsMatchIn(line)) {
                    violations += "$name:${idx + 1}: $trimmed"
                }
            }
        }
        assertTrue(
            "Found CJK outside exs/exf/exp calls in string table files:\n" + violations.joinToString("\n"),
            violations.isEmpty()
        )
    }

    @Test
    fun expressiveXmlKeyAndPlaceholderParity() {
        val enStrings = parseAndroidStringsXml(exEnXml)
        val zhStrings = parseAndroidStringsXml(exZhXml)

        assertTrue("Expected expressive_strings.xml to be populated", enStrings.size > 1000)

        val missingInZh = enStrings.keys - zhStrings.keys
        val extraInZh = zhStrings.keys - enStrings.keys
        assertTrue("Keys in values/expressive_strings.xml missing from values-zh-rCN: $missingInZh", missingInZh.isEmpty())
        assertTrue("Extra keys in values-zh-rCN/expressive_strings.xml: $extraInZh", extraInZh.isEmpty())

        val cjkInEnglish = mutableListOf<String>()
        val emptyValues = mutableListOf<String>()
        val placeholderMismatches = mutableListOf<String>()

        for ((key, enVal) in enStrings) {
            val zhVal = zhStrings.getValue(key)
            if (enVal.isBlank() || zhVal.isBlank()) {
                emptyValues += key
            }
            if (cjkRegex.containsMatchIn(enVal)) {
                cjkInEnglish += "$key=$enVal"
            }
            val enPlaceholders = extractPlaceholders(enVal)
            val zhPlaceholders = extractPlaceholders(zhVal)
            if (enPlaceholders != zhPlaceholders) {
                placeholderMismatches += "$key: en=$enPlaceholders vs zh=$zhPlaceholders"
            }
        }

        assertTrue("Empty string values: $emptyValues", emptyValues.isEmpty())
        assertTrue("CJK characters found in English expressive_strings.xml:\n" + cjkInEnglish.take(20).joinToString("\n"), cjkInEnglish.isEmpty())
        assertTrue("Format placeholder mismatches between EN and ZH expressive_strings.xml:\n" + placeholderMismatches.take(20).joinToString("\n"), placeholderMismatches.isEmpty())
    }

    @Test
    fun upstreamKeysExistInEnglishAndBundledChineseWithMatchingPlaceholders() {
        val upstreamEn = parseAndroidStringsXml(upstreamEnXml)
        val upstreamZh = parseAndroidStringsXml(upstreamZhXml)
        val refRegex = Regex("""UpstreamR\.string\.([A-Za-z0-9_]+)""")

        val referencedKeys = linkedSetOf<String>()
        for (name in stringTableFiles) {
            val content = File(expressiveSrcDir, name).readText(Charsets.UTF_8)
            for (match in refRegex.findAll(content)) {
                referencedKeys += match.groupValues[1]
            }
        }

        assertTrue("Expected Expressive UI to reuse upstream Telegram keys", referencedKeys.size >= 50)

        val missingInEn = referencedKeys.filter { it !in upstreamEn }
        val missingInZh = referencedKeys.filter { it !in upstreamZh }
        assertTrue("Referenced upstream keys missing in values/strings.xml: $missingInEn", missingInEn.isEmpty())
        assertTrue("Referenced upstream keys missing in values-zh-rCN/strings.xml: $missingInZh", missingInZh.isEmpty())

        val mismatches = mutableListOf<String>()
        for (key in referencedKeys) {
            val enPh = extractPlaceholders(upstreamEn.getValue(key))
            val zhPh = extractPlaceholders(upstreamZh.getValue(key))
            if (enPh != zhPh) {
                mismatches += "$key: en=$enPh vs zh=$zhPh"
            }
        }
        assertTrue("Upstream key placeholder mismatches:\n" + mismatches.joinToString("\n"), mismatches.isEmpty())
    }

    @Test
    fun expressiveFallbackHelpersWorkInJvmWithoutAndroidContext() {
        assertFalse(Ex.search.isBlank())
        assertFalse(Ex.savedMessages.isBlank())
        assertFalse(Ex.delete.isBlank())
        assertEquals("已选 3 个", ExDialogs.selected2(3))
        assertEquals("搜索语言", ExSettings.searchLanguages)
    }

    private fun parseAndroidStringsXml(file: File): Map<String, String> {
        assertTrue("Missing XML file: $file", file.isFile)
        val factory = DocumentBuilderFactory.newInstance()
        val doc = factory.newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val result = LinkedHashMap<String, String>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) {
                result[name] = el.textContent ?: ""
            }
        }
        return result
    }

    private fun extractPlaceholders(value: String): List<String> =
        placeholderRegex.findAll(value)
            .map { it.value }
            .filter { it != "%%" }
            .sorted()
            .toList()

    /**
     * Comment- and template-aware scanner returning (lineNumber, textSegment) pairs for any string literal containing CJK text.
     */
    private fun scanCjkStringLiterals(src: String): List<Pair<Int, String>> {
        val results = mutableListOf<Pair<Int, String>>()
        val n = src.length
        var i = 0

        fun lineAt(offset: Int): Int = src.substring(0, offset).count { it == '\n' } + 1

        fun scanRange(start: Int, stopAtBrace: Boolean): Int {
            var pos = start
            var braceDepth = 0
            while (pos < n) {
                val c = src[pos]
                if (stopAtBrace) {
                    if (c == '{') {
                        braceDepth++
                        pos++
                        continue
                    } else if (c == '}') {
                        if (braceDepth == 0) return pos
                        braceDepth--
                        pos++
                        continue
                    }
                }
                when {
                    c == '/' && pos + 1 < n && src[pos + 1] == '/' -> {
                        while (pos < n && src[pos] != '\n') pos++
                    }
                    c == '/' && pos + 1 < n && src[pos + 1] == '*' -> {
                        pos += 2
                        var depth = 1
                        while (pos < n && depth > 0) {
                            if (src[pos] == '/' && pos + 1 < n && src[pos + 1] == '*') {
                                depth++; pos += 2
                            } else if (src[pos] == '*' && pos + 1 < n && src[pos + 1] == '/') {
                                depth--; pos += 2
                            } else {
                                pos++
                            }
                        }
                    }
                    pos + 2 < n && src[pos] == '"' && src[pos + 1] == '"' && src[pos + 2] == '"' -> {
                        val litStart = pos
                        pos += 3
                        val bodyStart = pos
                        while (pos + 2 < n && !(src[pos] == '"' && src[pos + 1] == '"' && src[pos + 2] == '"')) pos++
                        val body = src.substring(bodyStart, pos)
                        if (cjkRegex.containsMatchIn(body)) results += lineAt(litStart) to body
                        pos = (pos + 3).coerceAtMost(n)
                    }
                    c == '"' -> {
                        val litStart = pos
                        pos++
                        val textBuf = StringBuilder()
                        while (pos < n && src[pos] != '"') {
                            val ch = src[pos]
                            if (ch == '\\' && pos + 1 < n) {
                                textBuf.append(src[pos]).append(src[pos + 1])
                                pos += 2
                            } else if (ch == '$' && pos + 1 < n && src[pos + 1] == '{') {
                                pos = scanRange(pos + 2, stopAtBrace = true) + 1
                            } else if (ch == '$' && pos + 1 < n && (src[pos + 1].isLetter() || src[pos + 1] == '_')) {
                                pos++
                                while (pos < n && (src[pos].isLetterOrDigit() || src[pos] == '_')) pos++
                            } else {
                                textBuf.append(ch)
                                pos++
                            }
                        }
                        val text = textBuf.toString()
                        if (cjkRegex.containsMatchIn(text)) {
                            results += lineAt(litStart) to text
                        }
                        pos = (pos + 1).coerceAtMost(n)
                    }
                    c == '\'' -> {
                        pos++
                        while (pos < n && src[pos] != '\'') {
                            pos += if (src[pos] == '\\' && pos + 1 < n) 2 else 1
                        }
                        pos = (pos + 1).coerceAtMost(n)
                    }
                    else -> pos++
                }
            }
            return pos
        }

        scanRange(0, stopAtBrace = false)
        return results
    }
}
