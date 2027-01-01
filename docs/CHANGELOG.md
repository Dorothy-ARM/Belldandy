# Changelog

What's new and fixed in Hoshi Reader Android.
Release notes for v1.4.0 and earlier are in [CHANGELOG_ARCHIVE.md](CHANGELOG_ARCHIVE.md).

## [Unreleased]

### Added

- In English lookups, tap a sense number to select just that definition for Anki, or select text to override it with `{selection-or-sense}`.
- In English, open `≡ N` for a dictionary with at least 8 senses to filter by part of speech, idiom, phrasal verb or keyword and jump to a definition without changing your Anki selection.
- For the first result of an English lookup, the sense directory can use nearby words offline to highlight matching phrases or suggest a part of speech when the context is clear.
- English profiles can use [Lapis-EN](../templates/Lapis-EN/README.md) or Lapis with IPA readings and a focused definition.
- Selecting Lapis-EN in an English profile applies its recommended fields over an unchanged built-in preset and keeps custom mappings.
- Lapis-EN shows the source sentence above the definition, populates `ShortSentence` offline via `{short-sentence}` for long sentences (with a front-card toggle to expand the full sentence and seamless fallback to the full sentence and audio when short or unsafe to split), groups IPA readings by accent flag, and labels Word/Sentence audio controls cleanly across header, fixed, and inline layouts.
- Direct Lapis-EN exports slim dictionary CSS and redundant markup without dropping definition text, preserve conditional/adaptive dictionary styles and focused-sense wrappers, drop optional `ShortSentence` and deduplicate repeated first-dictionary pages before omitting reference tabs, and skip the confirmation dialog when a very large entry still needs reduction.
- English lookups keep the complete sentence across wrapped lines in EPUB paragraphs and highlight the tapped occurrence.
- English profiles can transcribe audiobooks offline on 64-bit devices using the built-in Verdandi engine (downloading a ~10.4 MiB ZipFA model on first use), align speech directly to publication EPUB text with 20 ms word boundaries, UK/US spelling and small-number normalization, pause-aware timing, readability duration floors, and local CTC acoustic gap refinement (including on re-match), resume from saved progress without overwriting an existing completed match on pause, export generated subtitles as SRT, and restore previously imported subtitles.
- English profiles apply English-friendly left alignment, line-height inheritance, hyphenation, and line-wrapping to body prose in horizontal reading without altering Japanese layout or centered/right-aligned headings and verse, offer a one-tap English typography preset with comfortable font size and margins, and include six downloadable open-source English reading fonts (Literata, Source Serif 4, Newsreader, EB Garamond, Inter, and Atkinson Hyperlegible Next) isolated to English profiles.
- Multilingual statistics infer Japanese and Korean titles for older untagged books, keep remaining untagged books visible under **Unclassified** with local per-book and bulk language assignment, display English exclusively in words and Japanese exclusively in characters, summarize **All Languages** by reading duration with per-language breakdowns, and animate goal ring and summary card transitions outside E-ink mode.

### Changed

- Belldandy Android v1.0.0 shares the identifier `misaka.dorothy1210.belldandy` with [Belldandy Desktop](https://github.com/Dorothy-ARM/Belldandy-Desktop) and installs alongside earlier builds (`moe.antimony.hoshi.en`) and official Hoshi Reader, so you can [back up, restore and check your data](../README.md#installation-profiles--upstream-sync) before removing the old app.
- Pure Japanese setups without an English profile continue to use the original Hoshi statistics dashboard and subtitle import behavior. Once an English profile exists, Statistics defaults to the active global profile's language (Japanese or English) so English reading never mixes into Japanese totals.
- English phrase lookup recognizes dictionary abbreviations such as sb and sth, and avoids joining verbs to particles across relative clauses.
- Belldandy hides in-app update controls and sponsor links in Settings; updates are installed directly from GitHub Releases.
- Outside English profiles, **Fetch decks and note types** warns you before resetting decks, note types and field mappings to the Hoshi defaults.
- In English profiles, **Fetch decks and note types** keeps existing bindings and mappings for note types that are still available.

### Fixed

- Backups and restores continue across screen rotation or navigation, reject mismatched, empty, or corrupted backup archives before modifying your library or Google Drive sync, pause active readers, playback, transcriptions, and Drive restarts while restoring books, and refresh dictionary settings and search results after restoring dictionaries.
- Audiobook playback progress save failures now show an error and retry on the next save instead of crashing the app.
- English lookup popups keep accurate AnkiDroid duplicate status for `{selected-sense}` cards when you jump to another word right after mining and navigate back, English subtitle matching keeps the panel open until matching finishes and applies saved subtitles even if dismissed right after saving, and English audiobook transcription checks audio content fingerprints before reusing saved checkpoints for a replaced file at the same URI.
- English sentence extraction no longer splits sentences after coordinate honorific titles such as `Mr. and Mrs.` or `Dr. & Mrs.`, keeps quoted questions, exclamations, and ellipses attached to following dialogue tags (`“Are you sure?” she whispered.`, `“Where do you come from?” Harry asked.`, `"Oh, no!" I cried.`) without merging distinct action sentences, and handles closing quotes, ellipses, meridiem/country abbreviations (`p.m.`, `U.S.`), and single-letter labels (`plan A.`) accurately.
- English TTS splits declarative sentences at periods, collapses soft EPUB source line wraps inside paragraphs, and re-segments chapters when switching between English and non-English profiles without changing Japanese TTS behavior.
- English audiobook matching no longer skips normal chapters whose paths merely contain `toc` or `caution` substrings (such as `stock.xhtml` or `Stockholm/chapter01.xhtml`), and the Audiobook panel defaults to Subtitles on English profiles instead of running Japanese Nakuru transcription over English books.
- Japanese lookups scan across line break tags again and clear the selected dictionary when returning through popup history.
- Japanese profiles use the original subtitle matching and sentence audio rules even when a chapter contains English dialogue.
- English dictionary exports now include all definitions when entries from the same dictionary are non-contiguous, word selection keeps accented words intact and stops sentences at blank lines across inline formatting, and exported Anki sentence audio no longer pulls in distant cues whose text appears inside another word.
- English audiobook transcription now keeps saved progress across audio with slightly inaccurate duration headers or silence-only pauses, rejects truncated short audio and silence-only files instead of marking them complete, preserves checkpoints and external subtitle backups across non-destructive book/sync operations and transient read errors, runs recognition at background priority so reading stays responsive while transcribing, reverts the reader to existing subtitles if final alignment fails, reports failed speech-model deletions, recovers chapter openings after large front-matter/TOC skips or long audio interludes without pulling in TOC decoys, and will not overwrite Japanese transcription matches when restoring an external subtitle backup.
- English lookup popups no longer lock sibling Anki format buttons after a failed mine, keep your scroll position when navigating back quickly after a redirect, and English subtitle imports normalize out-of-order SRT timestamps for playback timeline seeking while showing cue match percentages only for imported subtitles.
- Manual language overrides for untitled books in English statistics now persist and apply cleanly without carrying over to a different book in the same folder.

## [v1.6.0] - 2026-12-21

### Added

- Scroll through the entire book and select text across chapters in continuous mode ([#110](https://github.com/HuangAntimony/Hoshi-Reader-Android/issues/110), [#185](https://github.com/HuangAntimony/Hoshi-Reader-Android/issues/185)).
- Choose **Curl** or **Card** page turns in paginated mode, or turn animations off ([#91](https://github.com/HuangAntimony/Hoshi-Reader-Android/issues/91)).
- Drag the progress bar to preview chapters and jump to a new reading position.
- Turn off text centering in **Paragraph Mode**.
- Swipe across book spines to preview covers, or browse your library in a grid or list.
- Search your library by title, author, shelf or series.
- Browse automatically grouped series and edit series names and volume numbers.
- Drag books to reorder them on a shelf and sync the order across devices.
- Select books across shelves and search results to move, delete or mark them as read or unread in bulk.
- Set or edit the date you finished a book, or leave it unknown.
- When marking a book as read, you can remove its EPUB from your device and Google Drive while keeping the cover and reading history.
- Remove several local copies at once while keeping the books on Google Drive.
- Use the volume keys to page through your library and search results.
- Adjust the volume separately for each audiobook ([#181](https://github.com/HuangAntimony/Hoshi-Reader-Android/issues/181)).
- Create and test lookup links for other apps and choose which dictionary profile to use.
- Create AnkiConnect cards offline and send them when you reconnect.
- Search for Anki template placeholders, choose a definition style and show readings above kanji.

### Changed

- Switch tabs without losing your place in **Settings**.
- E-ink mode skips button animations and leaves the background undimmed behind dialogs.
- **Disable Swipe Page Turns** replaces the swipe distance slider.
- Search the book from any **Contents** tab and return to where you left off.
- Swipe through illustrations in **Gallery** and keep your place after viewing one full screen.
- **Dictionary** keeps your last 1,000 distinct searches, up from 100, and groups them by day.
- Japanese lookups recognize older spellings like 思ふ and emphatic negatives like 聞きやしない.
- Text-to-speech remembers your preferred source for each language and your voice and speed settings for each source.
- **Statistics** shows today’s reading time and character count alongside your daily goal.
- For books marked as read, tracking starts only when you turn it on manually.
- If you upgrade directly from a version earlier than v1.3.3, you may need to reimport books and set up your preferences and Anki card formats again.

### Fixed

- Retrying a failed EPUB import no longer reports success when the book is still missing.
- Books downloaded from Google Drive now reopen in the correct chapter.
- Opening a very large illustration full screen no longer crashes the app.
- In **Paragraph Mode**, tapping a blank area closes the dictionary popup without advancing the page.
- Local word audio now favors recordings that match the dictionary reading.
- Bluetooth headset and car controls now follow your audiobook **Skip Action** setting ([#186](https://github.com/HuangAntimony/Hoshi-Reader-Android/issues/186)).
- Audiobook transcription no longer skips opening lines when the narrator repeats them later.
- Transcription can now start on M4B audiobooks with damaged audio at the very beginning ([#183](https://github.com/HuangAntimony/Hoshi-Reader-Android/issues/183)).

## [v1.5.0] - 2026-11-10

### Added

- Read books aloud using device, online, or self-hosted text-to-speech with voice previews, separate narration and dialogue voices, custom pronunciation per book or across your library, and sentence audio export to Anki via `{sentence-audio}`.
- Sync your library and reading activity with Hoshi on iOS through Google Drive and download books on demand, even on devices without Google Play Services.
- Show reading progress in pages for the current chapter and the whole book.
- Use dedicated Chinese and Korean profiles with automatic profile switching by book language, pinyin grouping for Chinese, and lookup of inflected Korean words.
- App language switching now works on Android 8–12.
- Mark books as read from the bookshelf, or choose **Mark Unread** to reset a book’s reading position and statistics.
- Use kuma3 Anki to create cards.
- Enable **Exit Reader on First Back** to leave the reader with one Back action.
- Revisit or delete up to 100 recent dictionary searches, including lookups from other apps.
- Use a local word-audio database from its original location to save storage.
- View and export recent errors and crash reports from Diagnostics.

### Changed

- Replace Visual Novel Mode with Paragraph Mode, which centers text and offers animated text reveal, sentence limits, and tap-to-advance.
- Use an optional sentence replay button and see the current sentence and book cover in system media controls for audiobook and text-to-speech playback.
- Improve Japanese audiobook transcription with more accurate matching for repeated passages and resumable model downloads.
- Browse Statistics with previous and next buttons and see the current period update automatically as the date changes.
- Edit individual reading sessions in Statistics and count reading time on the correct day when a session crosses your daily reset.
- Reimport a dictionary ZIP to replace the installed dictionary with the same title and type.
- Preserve more of the original EPUB layout, including blank space and image margins.
- Recommend LINE Seed JP and replace BIZ UDPGothic with BIZ UDGothic.
- Find updates more easily in About, including the option to install the latest development preview.

### Fixed

- Play local word audio for capitalized terms when the recording uses the lowercase spelling ([#177](https://github.com/HuangAntimony/Hoshi-Reader-Android/issues/177)).
- Keep the line you tap in the Custom CSS editor visible when the keyboard opens ([#126](https://github.com/HuangAntimony/Hoshi-Reader-Android/issues/126)).
- Open books with long chapters or large tables of contents faster and keep page turns responsive.
- Refresh progress and recent reading order promptly when you return to the bookshelf.
- Prevent duplicate shelf names from disrupting book assignments.
- Restore missing illustrations and covers in more EPUBs.
- Hide the status bar when viewing an illustration fullscreen.
- Fix clipped text and position drift in continuous reading.
- Keep selection controls usable across paragraphs and fix highlighting around furigana.
- Keep lookup buttons visible and audio menus inside the popup.
- Recognize more Japanese inflections and keep names with middle dots intact in lookups.
- Avoid repeated error messages when automatic update checks fail.
