package com.flowdictation.android

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FormattingEngineGoldenTest {
    @Test fun chatKeepsInitialsAndProtectedVocabularyPunctuation() {
        val field = FormattingEngine.Field(safeMultiline = true)
        val settings = FormattingEngine.Settings(wholeMessage = true)
        assertEquals("Thanks J.", FormattingEngine.format(FormattingEngine.Request("Thanks J.", "chat", field, settings)).text)
        assertEquals("Use the Inc.", FormattingEngine.format(FormattingEngine.Request(
            "Use the Inc.", "chat", field, settings.copy(vocabulary = listOf("Inc.")),
        )).text)
    }

    @Test fun everySharedGoldenCaseMatchesExactly() {
        val file = repoFile("design/2.3/formatting/golden-cases.json")
        val cases = JSONObject(file.readText(Charsets.UTF_8)).getJSONArray("cases")
        assertTrue("golden file must not silently lose reviewed cases", cases.length() >= 342)
        val ids = mutableSetOf<String>()
        val mismatches = mutableListOf<String>()
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val id = case.getString("id")
            assertTrue("duplicate golden id $id", ids.add(id))
            val result = FormattingEngine.format(requestFromCase(case))
            val expected = case.getJSONObject("expected")
            if (expected.getString("text") != result.text) {
                mismatches += "$id text: expected <${expected.getString("text").replace("\n", "\\n")}> actual <${result.text.replace("\n", "\\n")}>"
            }
            if (expected.getString("disposition").uppercase() != result.disposition.name) {
                mismatches += "$id disposition: expected ${expected.getString("disposition")} actual ${result.disposition.name}"
            }
            if (case.has("tripwire_before")) {
                val actual = FormattingEngine.meaningWordsPreserved(case.getString("tripwire_before"), case.getString("tripwire_after"))
                if (case.getBoolean("tripwire_preserved") != actual) mismatches += "$id tripwire: expected ${case.getBoolean("tripwire_preserved")} actual $actual"
            }
        }
        assertEquals("runner must execute every decoded case", cases.length(), ids.size)
        assertTrue("shared golden mismatches (${mismatches.size}):\n${mismatches.take(80).joinToString("\n")}", mismatches.isEmpty())
    }

    @Test fun everyParityCaseMatchesAndWritesAFullComparisonReport() {
        val relative = "design/2.3/formatting/parity-cases.json"
        val cases = JSONObject(repoFile(relative).readText(Charsets.UTF_8)).getJSONArray("cases")
        assertEquals("parity fixture must stay frozen", 543, cases.length())
        val ids = mutableSetOf<String>()
        val mismatches = mutableListOf<String>()
        val rows = (0 until cases.length()).map { index ->
            val case = cases.getJSONObject(index)
            val id = case.getString("id")
            assertTrue("duplicate parity id $id", ids.add(id))
            val result = FormattingEngine.format(requestFromCase(case))
            val expected = case.getJSONObject("expected")
            val expectedText = expected.getString("text")
            val expectedDisposition = expected.getString("disposition").uppercase()
            val matched = result.text == expectedText && result.disposition.name == expectedDisposition
            if (!matched) {
                mismatches += "$id expected <${expectedText.replace("\n", "\\n")}>/${expectedDisposition.lowercase()} " +
                    "actual <${result.text.replace("\n", "\\n")}>/${result.disposition.name.lowercase()}"
            }
            JSONObject()
                .put("id", id)
                .put("raw", case.getString("raw"))
                .put("expected", expectedText)
                .put("actual", result.text)
                .put("expected_disposition", expectedDisposition.lowercase())
                .put("disposition", result.disposition.name.lowercase())
                .put("matched", matched)
        }
        val reportDir = File(repositoryRoot(), "android/build/reports/wren-formatting").apply { mkdirs() }
        File(reportDir, "kotlin-parity-results.json").writeText(
            JSONObject().put("source", relative).put("matched", rows.count { it.getBoolean("matched") })
                .put("total", rows.size).put("rows", JSONArray(rows)).toString(2) + "\n",
            Charsets.UTF_8,
        )
        assertEquals("runner must execute every parity case", cases.length(), ids.size)
        assertTrue("parity mismatches (${mismatches.size}):\n${mismatches.take(80).joinToString("\n")}", mismatches.isEmpty())
    }

    @Test fun vocabularyReplacementIsSinglePassAndProtectedAfterward() {
        val request = FormattingEngine.Request(
            raw = "Use wren note with twenty boxes.",
            context = "notes",
            field = FormattingEngine.Field(safeMultiline = true),
            vocabulary = listOf(
                FormattingEngine.Vocabulary("Wrennote", listOf("wren note")),
                FormattingEngine.Vocabulary("Notebook", listOf("Wrennote")),
            ),
        )
        assertEquals("Use Wrennote with 20 boxes.", FormattingEngine.format(request).text)
    }

    @Test fun singleLineAndSearchApplyOnlyOneVocabularyPass() {
        val vocabulary = listOf(
            FormattingEngine.Vocabulary("second", listOf("one")),
            FormattingEngine.Vocabulary("third", listOf("second")),
        )
        val settings = FormattingEngine.Settings(
            formatting = false,
            commands = true,
            legacyCleanup = true,
            polish = true,
            modelAvailable = true,
        )
        fun formatted(kind: String) = FormattingEngine.format(
            FormattingEngine.Request(
                raw = "  one  second new line twenty dollars period  ",
                context = "notes",
                field = FormattingEngine.Field(kind, safeMultiline = false),
                settings = settings,
                vocabulary = vocabulary,
                polishCandidate = "This must stay unused.",
                polishElapsedMs = 1,
                textBefore = "Before",
                textAfter = "after",
            ),
        )

        for (kind in listOf("single_line", "search")) {
            val result = formatted(kind)
            assertEquals("  second  third new line twenty dollars period  ", result.text)
            assertEquals(FormattingEngine.Disposition.INSERT, result.disposition)
        }
    }

    @Test fun literalAndBlockedFieldsNeverApplyVocabulary() {
        val raw = "one new line twenty dollars"
        val vocabulary = listOf(FormattingEngine.Vocabulary("second", listOf("one")))
        for (kind in listOf("code", "terminal")) {
            val result = FormattingEngine.format(FormattingEngine.Request(
                raw, "notes", FormattingEngine.Field(kind, safeMultiline = true), vocabulary = vocabulary,
            ))
            assertEquals(raw, result.text)
            assertEquals(FormattingEngine.Disposition.INSERT, result.disposition)
        }
        for (kind in listOf("password", "excluded")) {
            val result = FormattingEngine.format(FormattingEngine.Request(
                raw, "notes", FormattingEngine.Field(kind, safeMultiline = true), vocabulary = vocabulary,
            ))
            assertEquals(raw, result.text)
            assertEquals(FormattingEngine.Disposition.BLOCKED, result.disposition)
        }
        val leaveAlone = FormattingEngine.format(FormattingEngine.Request(
            raw, "leave_alone", FormattingEngine.Field(safeMultiline = true), vocabulary = vocabulary,
        ))
        assertEquals(raw, leaveAlone.text)
        assertEquals(FormattingEngine.Disposition.INSERT, leaveAlone.disposition)
    }

    @Test fun vocabularyOnlyFieldsKeepTargetAndNewlineGuards() {
        val vocabulary = listOf(FormattingEngine.Vocabulary("first\nsecond", listOf("split")))
        val changedTarget = FormattingEngine.format(FormattingEngine.Request(
            "split", "notes", FormattingEngine.Field("search", safeMultiline = false, targetUnchanged = false),
            vocabulary = vocabulary,
        ))
        assertEquals("split", changedTarget.text)
        assertEquals(FormattingEngine.Disposition.REVIEW_ONLY, changedTarget.disposition)

        for (kind in listOf("single_line", "search")) {
            val result = FormattingEngine.format(FormattingEngine.Request(
                "split", "notes", FormattingEngine.Field(kind, safeMultiline = false), vocabulary = vocabulary,
            ))
            assertEquals("first\nsecond", result.text)
            assertEquals(FormattingEngine.Disposition.REVIEW_ONLY, result.disposition)
            assertEquals("This field needs one line. Review your words.", result.changeSummary)
        }
    }

    @Test fun connectiveAndDoesNotHideFollowingMoney() {
        val field = FormattingEngine.Field(safeMultiline = true)
        fun formatted(raw: String) = FormattingEngine.format(FormattingEngine.Request(raw, "notes", field)).text

        assertEquals("I have 3 kids and $20.", formatted("I have three kids and twenty dollars."))
        assertEquals("I paid $5 and €20.", formatted("I paid five dollars and twenty euros."))
        assertEquals("We paid $5.20 and €30.", formatted("We paid five dollars and twenty cents and thirty euros."))
        assertEquals(
            "The quote says hundred twenty dollars and one hundred and and five euros.",
            formatted("The quote says hundred twenty dollars and one hundred and and five euros."),
        )
    }

    @Test fun commandTrimmingNeverRemovesARealLetter() {
        val request = FormattingEngine.Request(
            raw = "That, full stop.",
            context = "notes",
            field = FormattingEngine.Field(safeMultiline = true),
        )
        assertEquals("That.", FormattingEngine.format(request).text)
    }

    @Test fun compoundOrdinalsUseTheGeneralTensGrammar() {
        val field = FormattingEngine.Field(safeMultiline = true)
        fun formatted(raw: String) = FormattingEngine.format(FormattingEngine.Request(raw, "notes", field)).text
        assertEquals("The 41st shipment arrived.", formatted("The forty first shipment arrived."))
        assertEquals("This is the 79th attempt.", formatted("This is the seventy ninth attempt."))
        assertEquals("Use the 90th row.", formatted("Use the ninetieth row."))
        assertEquals("Check the 41st pallet.", formatted("Check the forty first pallet."))
        assertEquals("Inspect our 2nd prototype.", formatted("Inspect our second prototype."))
    }

    @Test fun knownSingleLineFieldOverridesAContradictoryMultilineFact() {
        val raw = "First.\nSecond."
        val result = FormattingEngine.format(
            FormattingEngine.Request(raw, "notes", FormattingEngine.Field("single_line", safeMultiline = true)),
        )
        assertEquals(raw, result.text)
        assertEquals(FormattingEngine.Disposition.REVIEW_ONLY, result.disposition)
        assertEquals("This field needs one line. Review your words.", result.changeSummary)
    }

    @Test fun shortChatStopHandlesContractionsButKeepsQuotesAndBullets() {
        val field = FormattingEngine.Field(safeMultiline = true)
        fun formatted(raw: String) = FormattingEngine.format(
            FormattingEngine.Request(raw, "chat", field, FormattingEngine.Settings(wholeMessage = true)),
        ).text
        assertEquals("I'll be there", formatted("I'll be there."))
        assertEquals("I don't know", formatted("I don't know."))
        assertEquals("I don’t know", formatted("I don’t know."))
        assertEquals("Yes, thank you", formatted("Yes, thank you."))
        assertEquals("She said 'Thanks.'", formatted("She said 'Thanks.'"))
        assertEquals("- Thanks.", formatted("- Thanks."))
    }

    @Test fun frozenNumberSetsProduceAVisibleExactScore() {
        scoreHeldout("research/2.3-numbers/heldout.jsonl", 150)
        scoreHeldout("research/2.3-numbers/heldout-extra.jsonl", 60)
    }

    @Test fun sharedWholeEngineBenchmarkReportsNearestRankP95() {
        val data = JSONObject(repoFile("research/2.3-numbers/engine-benchmark-inputs.json").readText(Charsets.UTF_8))
        val array = data.getJSONArray("workloads")
        val workloads = (0 until array.length()).map { array.getJSONObject(it) }
        assertEquals(8, workloads.size)
        val request: (String) -> FormattingEngine.Request = { raw ->
            FormattingEngine.Request(raw, "notes", FormattingEngine.Field("prose", true, true))
        }
        for (size in listOf(40, 120)) {
            val group = workloads.filter { it.getInt("words") == size }
            assertEquals(4, group.size)
            val inputs = group.map { it.getString("raw") }
            repeat(400) { index -> FormattingEngine.format(request(inputs[index % inputs.size])) }
            val samples = LongArray(1_000) { index ->
                val raw = inputs[index % inputs.size]
                val start = System.nanoTime()
                FormattingEngine.format(request(raw))
                System.nanoTime() - start
            }.sorted()
            val p95 = samples[949] / 1_000_000.0
            val median = (samples[499] + samples[500]) / 2_000_000.0
            println("WREN_FORMATTING_BENCH words=$size median_ms=$median p95_ms=$p95")
            assertTrue("benchmark must return finite timing", p95 >= 0.0)
        }
    }

    private fun scoreHeldout(relative: String, expectedRows: Int) {
        val file = repoFile(relative)
        val rows = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.map(::JSONObject)
        assertEquals("frozen heldout row count for ${file.name}", expectedRows, rows.size)
        val results = rows.map { row ->
            val result = FormattingEngine.format(
                FormattingEngine.Request(row.getString("raw"), context = "unknown", field = FormattingEngine.Field(safeMultiline = true)),
            )
            JSONObject().put("id", row.getString("id")).put("raw", row.getString("raw"))
                .put("expected", row.getString("expected")).put("actual", result.text)
                .put("disposition", result.disposition.name.lowercase()).put("matched", result.text == row.getString("expected"))
        }
        val correct = results.count { it.getBoolean("matched") }
        println("WREN_NUMBERS_HELDOUT ${file.name}: $correct/${rows.size} exact")
        val reportDir = File(repositoryRoot(), "android/build/reports/wren-formatting").apply { mkdirs() }
        File(reportDir, "kotlin-${file.nameWithoutExtension}-results.json").writeText(
            JSONObject().put("source", relative).put("correct", correct).put("total", rows.size).put("rows", JSONArray(results)).toString(2) + "\n",
            Charsets.UTF_8,
        )
    }

    private fun repoFile(relative: String): File = sequenceOf(File(relative), File("..", relative), File("../..", relative))
        .firstOrNull(File::isFile) ?: error("Required repository file is missing: $relative")

    private fun repositoryRoot(): File = sequenceOf(File("."), File(".."), File("../.."))
        .map { it.canonicalFile }.firstOrNull { File(it, "design/2.3/formatting/golden-cases.json").isFile }
        ?: error("Repository root not found")

    private fun requestFromCase(case: JSONObject): FormattingEngine.Request {
        val field = case.getJSONObject("field")
        val sourceSettings = case.getJSONObject("settings")
        val vocabularyReplacements = case.optJSONObject("vocabulary_replacements")?.let { replacements ->
            val result = mutableListOf<FormattingEngine.Vocabulary>()
            val aliases = replacements.keys()
            while (aliases.hasNext()) {
                val alias = aliases.next()
                result += FormattingEngine.Vocabulary(replacements.getString(alias), listOf(alias))
            }
            result
        }.orEmpty()
        return FormattingEngine.Request(
            raw = case.getString("raw"),
            context = case.getString("context"),
            field = FormattingEngine.Field(
                field.getString("kind"),
                field.getBoolean("safe_multiline"),
                field.getBoolean("target_unchanged"),
            ),
            settings = FormattingEngine.Settings(
                formatting = sourceSettings.getBoolean("formatting"),
                commands = sourceSettings.getBoolean("commands"),
                legacyCleanup = sourceSettings.getBoolean("legacy_cleanup"),
                polish = sourceSettings.getBoolean("polish"),
                grammar = sourceSettings.getBoolean("grammar"),
                spelling = sourceSettings.getBoolean("spelling"),
                flow = sourceSettings.getBoolean("flow"),
                modelAvailable = sourceSettings.getBoolean("model_available"),
                wholeMessage = sourceSettings.getBoolean("whole_message"),
                vocabulary = sourceSettings.getJSONArray("vocabulary").toStringList(),
            ),
            vocabulary = vocabularyReplacements,
            protectedNames = case.optJSONArray("protected_names")?.toStringList().orEmpty(),
            polishCandidate = case.optNullableString("polish_candidate"),
            polishElapsedMs = if (case.has("polish_elapsed_ms")) case.getLong("polish_elapsed_ms") else null,
            textBefore = case.optNullableString("text_before"),
            textAfter = case.optNullableString("text_after"),
        )
    }

    private fun JSONObject.optNullableString(name: String): String? = if (has(name) && !isNull(name)) getString(name) else null
    private fun org.json.JSONArray.toStringList(): List<String> = (0 until length()).map { getString(it) }
}
