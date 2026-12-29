# Android 1.4.0 (version code 6)

## Behavior

- Settings has a local vocabulary editor with heard-as aliases, deletion, and
  plain-text import/export (`term | alias1, alias2 | 2.0`). Aliases match whole
  words/phrases without regard to case, prefer the longest match, and do not
  cascade. Intentional mixed-case brand spellings survive; ordinary terms
  follow all-caps/title-case input. URLs and backtick code are protected.
- Saving edits in the transcript editor or History offers explicit Add/Skip
  vocabulary suggestions. A bounded word LCS finds 1?3-word substitutions;
  case/punctuation-only edits and common-word changes are excluded. At most
  three offers appear per save; no silent learning. The setting defaults on.
- Boost quiet voice defaults on: running RMS targets -20 dBFS, with gain at
  most +18 dB and a soft peak limiter. Digital silence/noise below the gain
  floor is not amplified. Raw input drives metering and the quiet warning,
  including when boost is off. Below -42 dBFS for more than 1.5 seconds shows
  an amber waveform and ?Speak a little louder.?
- Sensitive speech detection defaults to 0.35 when boost is on; Normal is 0.5.
  A changed detection setting is applied lazily on the next model load/use.
- While recording, holding the bubble pauses the take; releasing resumes it.
  Reads crossing a pause boundary are discarded. Paused audio is excluded
  from the timer, recorded duration, and five-minute capture cap. Existing
  tap-to-finish, idle hold-to-talk, drag and resize gestures are preserved.
- Spoken commands default on: new line, new paragraph, scratch that, period,
  comma, question mark. Formatting requires a phrase boundary; ordinary uses
  such as ?the period of time? are preserved. Scratch that removes the most
  recent sentence/segment. This is text processing, not semantic intent
  detection; disable it when dictating literal discussions of commands.
- Optional concise cleanup remains off by default. It removes discourse
  fillers, selected accidental repeats and conservative short explicit
  self-corrections, then fixes capitalization and punctuation spacing.
  Vocabulary, code spans and URLs are protected. Show original is available
  in the editor and History; original text is persisted only with history,
  otherwise only the latest result is retained in memory.
- About credits NVIDIA Parakeet with a CC-BY-4.0 license link.

## Decoder decision and evidence

**Fallback: post-transcription vocabulary replacement for all engines.** No
FluidVoice source was consulted, copied, translated, or paraphrased. Features
were implemented from the supplied behavior description and Flow's own code.

Inspected the installed sherpa-onnx 1.13.8 Kotlin configuration/API and the
matching upstream source:

- [Kotlin OfflineRecognizer configuration](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.8/sherpa-onnx/kotlin-api/OfflineRecognizer.kt)
  exposes hotwordsFile/hotwordsScore, modelingUnit/bpeVocab and stream hotwords.
- [NeMo transducer implementation](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.8/sherpa-onnx/csrc/offline-recognizer-transducer-nemo-impl.h)
  supports modified beam search, TDT and context graphs. BPE word encoding
  requires a matching encoder vocabulary or verified pre-tokenized pieces.
- Flow's Parakeet ModelImportFiles/ModelImportArchive currently retain three
  ONNX files and tokens.txt only. No matching BPE encoder vocabulary or
  validated Android hotword fixture is available in the installed model path.

API fields alone are insufficient evidence that arbitrary word lines are safe
and effective with this model. Keep greedy_search and empty hotwordsFile,
modelingUnit and bpeVocab. Boost is preserved as metadata but is inactive.
Term-only entries preserve spelling during cleanup; they do not bias ASR.
Alias changes are read after ASR, need no native recognizer reload, and leave
idle unloading intact. Hotword generation is deliberately not invoked.

## Privacy and word-list attribution

Vocabulary is `files/vocabulary.json`, written atomically. The existing
allowBackup=false and cloud/device-transfer exclusions cover it. Explicit
plain-text export is the backup route; import validates the whole batch before
saving. No new runtime network calls, permissions or audio uploads were added.

The common-word filter includes 20,000 distinct ASCII words in frequency order
from [IlyaSemenov/wikipedia-word-frequency](https://github.com/IlyaSemenov/wikipedia-word-frequency),
commit `325f6696e2e4fc31aee7ebfccad7601e4ac70168`,
`results/enwiki-2023-04-13.txt`. MIT notice is bundled in
`assets/common-english-LICENSE.txt`. It is a heuristic and can suppress some
proper-name suggestions; manually adding a term remains available.

## Verification

Verified locally on 14 October 2026, using JDK 17 and the SDK at
`.scratch-1.3/sdk`, with the shortened Windows PATH from the build instructions:

`gradlew.bat testDebugUnitTest assembleDebug lintDebug` ? **BUILD SUCCESSFUL**.

- 99 JVM tests across 16 suites; 0 failures, 0 errors, 0 skipped.
- All 62 existing tests still pass; 37 additional tests cover vocabulary
  serialization/import/replacement, LCS edit learning, gain/quiet detection,
  gesture policy, commands, cleanup, and the ordered five-term output fixture.
- Debug APK: `android/app/build/outputs/apk/debug/app-debug.apk`.
- Android lint completed successfully. No release build or signing changes.

An initial combined test caught an overly broad cleanup correction that could
remove ?send on Monday? from a sentence. The rule was narrowed and a regression
assertion now passes in the final run.

No physical device or emulator test has been run for 1.4. Microphone quality,
quiet/loud transitions on real hardware, bubble gestures with a keyboard,
model load times and spoken rare-word accuracy remain unverified. No audio
fixture containing the five rare terms is available, so no before/after ASR
word-error rate is claimed. The JVM five-term fixture checks deterministic
alias replacement only. With hotwords disabled, a hotwords-on load-time
comparison does not apply; Settings continues reporting actual load time.

## Later candidates

On-device language-model rewrite, live streaming preview, audio history and
per-app profiles remain outside 1.4. Verified BPE assets and on-device biasing
accuracy/stability measurements are prerequisites for enabling hotwords.
