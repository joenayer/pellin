package com.flowdictation.android

/**
 * The Settings search index (Round 5): every setting by the words a person
 * would type for it, mapped to the page that owns it. The Settings home
 * filters this list as the person types; a tap opens the owning page. The
 * index names settings, not screens, because that is what people search
 * for ("retention", "PIN", "colour") — the page is just where it lives.
 *
 * Pure data plus a pure matcher, so the search behaviour is unit-tested
 * without a device (see SettingsIndexTest).
 */
internal object SettingsIndex {

    data class Entry(
        val name: String,
        val keywords: String,
        val page: Class<out FlowActivity>,
    )

    val entries: List<Entry> = listOf(
        Entry("Speech model", "model parakeet whisper download language recognition engine", ModelSettingsActivity::class.java),
        Entry("Dictation language", "language auto detect english multilingual whisper", ModelSettingsActivity::class.java),
        Entry("Free memory after", "idle unload model memory ram min minutes", SettingsDictationActivity::class.java),
        Entry("Formatting", "formatting punctuation capitalisation cleanup text", SettingsDictationActivity::class.java),
        Entry("Cleanup style", "cleanup preset light standard filler words um", SettingsDictationActivity::class.java),
        Entry("Number conversion", "numbers digits conversion restricted full off amount percent", SettingsDictationActivity::class.java),
        Entry("Spoken commands", "commands voice send enter new line punctuation", SettingsDictationActivity::class.java),
        Entry("Phrase splitting", "phrase splitter sentences pauses long takes", SettingsDictationActivity::class.java),
        // G3 (Round 15): the entry name is the row's plain-language
        // display name ("Stop automatically when I pause"); the older
        // short name survives in the keywords.
        Entry("Stop automatically when I pause", "stop after silence auto stop silence pause end take automatically", SettingsDictationActivity::class.java),
        Entry("Live preview", "preview words while speaking streaming show words as i speak", SettingsDictationActivity::class.java),
        Entry("Learn from my edits", "learn edits corrections personalisation", SettingsDictationActivity::class.java),
        Entry("Automatic typing", "accessibility type other apps auto input", SettingsTypingActivity::class.java),
        Entry("Review before inserting", "review check before insert send", SettingsTypingActivity::class.java),
        Entry("Clipboard fallback", "manual clipboard copy paste fallback insert failed copy to clipboard only when i tap copy", SettingsTypingActivity::class.java),
        // G3 (Round 15): the floating-microphone switch itself, by the
        // name its row carries; the switch lives on the Typing page.
        Entry("Floating microphone", "bubble floating microphone overlay appear on top switch turn on", SettingsTypingActivity::class.java),
        Entry("Per-app styles", "app styles whatsapp email formal casual per app", AppStylesActivity::class.java),
        Entry("Phone permissions", "permissions android app info microphone", SettingsTypingActivity::class.java),
        Entry("Keep running in background", "battery unrestricted background reliability auto start reboot samsung sleeping apps", SettingsTypingActivity::class.java),
        Entry("Floating microphone appearance", "bubble colour transparency disc appearance", BubbleCustomizationActivity::class.java),
        Entry("Bubble size and hold", "bubble size touch hold behaviour controls", BubbleControlsActivity::class.java),
        Entry("Hide bubble in apps", "exclusions hide bubble apps blocklist", BubbleExclusionsActivity::class.java),
        // G3 (Round 15): the category and number-field rows on the
        // exclusions page, by their plain names.
        Entry("Bubble categories", "categories finance banking password managers authenticators exclusions kinds of apps", BubbleExclusionsActivity::class.java),
        Entry("Number fields", "number fields numeric keypads numpads amounts bubble hide", BubbleExclusionsActivity::class.java),
        Entry("Transparency", "transparency fade bubble appearance auto fade opacity", BubbleControlsActivity::class.java),
        Entry("Touch and hold", "touch hold bubble gesture pause discard hold to talk", BubbleControlsActivity::class.java),
        Entry("Custom vocabulary", "vocabulary words names dictionary add word", VocabularyActivity::class.java),
        Entry("Snippets", "snippets shortcuts phrases expand text", SnippetsActivity::class.java),
        // G3 (Round 15): the Sound page's dictation-feedback rows
        // (Stream E's rows; the index coordinates the names only —
        // "beep" is the plain word for the begin/end tones).
        Entry("Dictation sounds", "beep sounds tone tones earcon audio feedback dictation sounds", SettingsSoundActivity::class.java),
        Entry("Vibration", "vibration haptics vibrate feedback touch", SettingsSoundActivity::class.java),
        Entry("Hold to talk", "hold record button press talk", SettingsSoundActivity::class.java),
        Entry("Boost quiet voice", "boost quiet voice volume gain microphone soft", SettingsSoundActivity::class.java),
        Entry("Sensitive voice detection", "vad sensitive voice detection sensitivity background", SettingsSoundActivity::class.java),
        Entry("Only my voice", "voice profile speaker verification only my voice enroll", SettingsSoundActivity::class.java),
        Entry("Colour scheme", "colour scheme sea glass theme color palette", SettingsAppearanceActivity::class.java),
        Entry("Light or dark", "theme dark light system appearance mode", SettingsAppearanceActivity::class.java),
        Entry("Keep my dictations", "history keep save dictations record", SettingsPrivacyActivity::class.java),
        Entry("Keep original text", "original text retention history unedited keep the original words too", SettingsPrivacyActivity::class.java),
        Entry("Delete all history", "delete clear history erase dictations", SettingsPrivacyActivity::class.java),
        Entry("History retention", "retention days delete old history window keep how long to keep", SettingsPrivacyActivity::class.java),
        Entry("App lock", "lock pin biometric fingerprint privacy unlock passcode", AppLockActivity::class.java),
        Entry("Export settings", "export backup settings file save transfer", SettingsPrivacyActivity::class.java),
        Entry("Import settings", "import restore settings file load transfer", SettingsPrivacyActivity::class.java),
        Entry("Check for updates", "updates update version download install", SettingsAboutActivity::class.java),
        Entry("Privacy policy", "privacy policy data legal", SettingsAboutActivity::class.java),
        Entry("Report a bug", "bug report problem help support email", SettingsAboutActivity::class.java),
        Entry("About Pellin", "about version credits parakeet open source", SettingsAboutActivity::class.java),
        Entry("Why the floating microphone didn't appear", "diagnostics developer trace debug bubble segments", SettingsAdvancedActivity::class.java),
        Entry("Meeting speaker labels", "meeting speakers labels diarization experimental notes", SettingsAdvancedActivity::class.java),
    )

    /** Entries whose name or keywords contain every word of [query]. */
    fun search(query: String): List<Entry> {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        // One row per page: two settings on the same page matching one
        // query must not list the page twice — so the row that survives
        // must be the best-named match for the query, not whichever
        // entry happens to sit first in the list. An entry whose own
        // name matches beats one matched only through its keywords
        // (typing "retention" must surface "History retention", not a
        // neighbour that merely lists the word as an alias).
        val matches = entries.filter { entry ->
            val haystack = (entry.name + " " + entry.keywords).lowercase()
            words.all { it in haystack }
        }
        // R13: rank by match quality before the name/keyword split.
        // Plain substring matching let the letters of a short query
        // hide inside a longer word — "pin" matched "typing" — so the
        // settings actually named for the word (App lock's keywords
        // list "pin" as a whole word) ranked below pages that merely
        // contained its letters. A whole-word match (in the name, then
        // in name+keywords) outranks a substring-only match; nothing
        // that matched before stops matching.
        fun tier(entry: Entry): Int {
            val nameWords = entry.name.lowercase().split(NON_WORD).filter { it.isNotEmpty() }.toSet()
            if (words.all { it in nameWords }) return 0
            val allWords = (entry.name + " " + entry.keywords).lowercase()
                .split(NON_WORD).filter { it.isNotEmpty() }.toSet()
            if (words.all { it in allWords }) return 1
            val name = entry.name.lowercase()
            return if (words.all { it in name }) 2 else 3
        }
        return matches.sortedBy { tier(it) }.distinctBy { it.page }
    }

    private val NON_WORD = Regex("[^a-z0-9]+")
}
