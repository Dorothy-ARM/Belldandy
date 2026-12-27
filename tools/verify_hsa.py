"""Gate the Japanese implementation against the exact upstream commit, also after a merge."""
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
JAVA = "app/src/main/java/moe/antimony/hoshi/"
FEATURES = JAVA + "features/"
# Only integration points can differ. New upstream files are protected by default.
ADAPTERS = {JAVA + path + ".kt" for path in (
    "BuildCommit", "HoshiApplication", "MainActivity", "navigation/AppShell",
)} | {FEATURES + path + ".kt" for path in (
    "anki/AnkiRepository",
    "anki/AnkiSettingsRepository", "anki/AnkiView", "anki/AnkiViewModel",
    "dictionary/DictionarySearchIframe", "dictionary/DictionarySearchView",
    "dictionary/DictionarySearchViewModel", "dictionary/DictionarySettings", "dictionary/LookupPopupStack",
    "dictionary/ProcessTextLookupActivity", "dictionary/ProfilePopup",
    "reader/ReaderBehaviorView", "reader/ReaderChapterWebView", "reader/ReaderLookupPopupBridge",
    "reader/ReaderPageCounter", "reader/ReaderWebView", "sasayaki/SasayakiPlaybackController",
    "sasayaki/SasayakiPlayer", "sasayaki/SasayakiSheet", "sasayaki/SasayakiSheetState",
    "tts/TtsBookRepository", "tts/TtsPlaybackController", "tts/TtsViewModel",
    "update/AboutView", "update/UpdateDownloadManager", "update/UpdateScheduler",
)}
# Shared storage must keep the same DataStore instance and archive the language
# needed to classify deleted English books. Do not allow other changes here.
STORAGE = {
    FEATURES + "statistics/StatisticsSettings.kt": [
        ("private val Context.statisticsSettingsDataStore", "internal val Context.statisticsSettingsDataStore"),
    ],
    JAVA + "epub/BookRepository.kt": [
        ("old.epubRemoved != updated.epubRemoved\n",
         "old.epubRemoved != updated.epubRemoved ||\n            old.profileId != updated.profileId || old.bookLanguage != updated.bookLanguage\n"),
    ],
    JAVA + "epub/BookStatisticsStore.kt": [
        ("bookRoot.resolve(\"bookinfo.json\").readText()).characterCount }.getOrNull(),\n        )",
         "bookRoot.resolve(\"bookinfo.json\").readText()).characterCount }.getOrNull(),\n"
         "            bookLanguage = metadata.bookLanguage ?: previous.bookLanguage,\n"
         "            profileId = metadata.profileId ?: previous.profileId,\n        )"),
        ("seriesVolumeOverride = metadata.seriesVolumeOverride ?: previous.seriesVolumeOverride,\n        )",
         "seriesVolumeOverride = metadata.seriesVolumeOverride ?: previous.seriesVolumeOverride,\n"
         "            bookLanguage = metadata.bookLanguage ?: previous.bookLanguage,\n        )"),
    ],
    FEATURES + "reader/ReaderAppearanceViewModel.kt": [
        ("    private val selectionToApply = MutableStateFlow<ReaderFontSelection?>(null)\n"
         "    private var downloadJob: Job? = null\n",
         "    private val selectionToApply = MutableStateFlow<ReaderFontSelection?>(null)\n"
         "    private var downloadJob: Job? = null\n"
         "    private var activeProfileId: String = \"\"\n"
         "    private var pendingSelectionProfileId: String = \"\"\n"),
        ("    fun selectVariant(\n"
         "        familyId: String,\n"
         "        variantId: String,\n"
         "        origin: ReaderFontDownloadOrigin,\n"
         "    ) {\n"
         "        if (downloadJob?.isActive == true) return\n"
         "        error.value = null\n"
         "        failedSelection.value = null\n"
         "        val family = fontManager.fontFamilies().firstOrNull { it.id == familyId } ?: return\n"
         "        val variant = family.variants.firstOrNull { it.id == variantId } ?: return\n"
         "        val remote = variant.remoteFile\n"
         "        if (remote == null || variant.localFile != null) {\n"
         "            selectionToApply.value = ReaderFontSelection(familyId, variantId)\n"
         "            return\n"
         "        }\n",
         "    fun bindProfile(profileId: String) {\n"
         "        if (profileId.isEmpty()) return\n"
         "        if (activeProfileId.isNotEmpty() && activeProfileId != profileId) {\n"
         "            cancelDownload()\n"
         "            clearError()\n"
         "            selectionToApply.value = null\n"
         "            pendingSelectionProfileId = \"\"\n"
         "        }\n"
         "        activeProfileId = profileId\n"
         "    }\n\n"
         "    fun matchesSelectionProfile(profileId: String): Boolean =\n"
         "        profileId.isEmpty() || pendingSelectionProfileId == profileId\n\n"
         "    fun selectVariant(\n"
         "        familyId: String,\n"
         "        variantId: String,\n"
         "        origin: ReaderFontDownloadOrigin,\n"
         "        profileId: String = \"\",\n"
         "    ) {\n"
         "        if (downloadJob?.isActive == true) return\n"
         "        if (profileId.isNotEmpty()) activeProfileId = profileId\n"
         "        error.value = null\n"
         "        failedSelection.value = null\n"
         "        val family = fontManager.findFamily(familyId) ?: return\n"
         "        val variant = family.variants.firstOrNull { it.id == variantId } ?: return\n"
         "        val remote = variant.remoteFile\n"
         "        if (remote == null || variant.localFile != null) {\n"
         "            pendingSelectionProfileId = profileId\n"
         "            selectionToApply.value = ReaderFontSelection(familyId, variantId)\n"
         "            return\n"
         "        }\n"),
        ("                withContext(ioDispatcher) { fontManager.refresh() }\n"
         "                selectionToApply.value = ReaderFontSelection(familyId, variantId)\n"
         "            } catch (cancelled: CancellationException) {\n"
         "                throw cancelled\n"
         "            } catch (failure: Exception) {\n"
         "                error.value = UiText.Resource(R.string.reader_appearance_font_download_failed).withErrorDetails(failure)\n"
         "                failedSelection.value = ReaderFontSelectionRequest(familyId, variantId, origin)\n"
         "            } finally {\n",
         "                withContext(ioDispatcher) { fontManager.refresh() }\n"
         "                if (profileId.isEmpty() || activeProfileId.isEmpty() || activeProfileId == profileId) {\n"
         "                    pendingSelectionProfileId = profileId\n"
         "                    selectionToApply.value = ReaderFontSelection(familyId, variantId)\n"
         "                }\n"
         "            } catch (cancelled: CancellationException) {\n"
         "                throw cancelled\n"
         "            } catch (failure: Exception) {\n"
         "                if (profileId.isEmpty() || activeProfileId.isEmpty() || activeProfileId == profileId) {\n"
         "                    error.value = UiText.Resource(R.string.reader_appearance_font_download_failed).withErrorDetails(failure)\n"
         "                    failedSelection.value = ReaderFontSelectionRequest(familyId, variantId, origin)\n"
         "                }\n"
         "            } finally {\n"),
        ("    fun acknowledgeSelection(selection: ReaderFontSelection) {\n"
         "        selectionToApply.compareAndSet(selection, null)\n"
         "    }\n",
         "    fun acknowledgeSelection(selection: ReaderFontSelection) {\n"
         "        if (selectionToApply.compareAndSet(selection, null)) {\n"
         "            pendingSelectionProfileId = \"\"\n"
         "        }\n"
         "    }\n"),
    ],
    FEATURES + "reader/ReaderFontManager.kt": [
        ("    private var legacyAliases = readLegacyAliases()\n    private val _libraryState = MutableStateFlow(initialLibrary())\n",
         "    private var legacyAliases = readLegacyAliases()\n"
         "    @Volatile private var englishRecommendedFamilies: List<ReaderFontFamily> = EnglishRecommendedFontCatalog.families\n"
         "    private val _libraryState = MutableStateFlow(initialLibrary())\n"),
        ("    fun fontFamilies(): List<ReaderFontFamily> = _libraryState.value.families\n",
         "    fun fontFamilies(): List<ReaderFontFamily> = _libraryState.value.families\n\n"
         "    internal fun findFamily(familyId: String): ReaderFontFamily? =\n"
         "        fontFamilies().firstOrNull { it.id == familyId }\n"
         "            ?: englishRecommendedFamilies.firstOrNull { it.id == familyId }\n\n"
         "    internal fun pickerFamilies(isEnglish: Boolean): List<ReaderFontFamily> =\n"
         "        EnglishRecommendedFontCatalog.pickerFamilies(fontFamilies(), englishRecommendedFamilies, isEnglish)\n"),
        ("    internal fun resolveFont(\n"
         "        selectedFont: String,\n"
         "        familyId: String? = null,\n"
         "        variantId: String? = null,\n"
         "    ): Pair<ReaderFontFamily, ReaderFontVariant> {\n"
         "        val families = fontFamilies()\n"
         "        val explicitFamily = families.firstOrNull { it.id == familyId }\n",
         "    internal fun resolveFont(\n"
         "        selectedFont: String,\n"
         "        familyId: String? = null,\n"
         "        variantId: String? = null,\n"
         "        allowEnglishRecommended: Boolean = false,\n"
         "    ): Pair<ReaderFontFamily, ReaderFontVariant> {\n"
         "        val families = fontFamilies()\n"
         "        val explicitFamily = families.firstOrNull { it.id == familyId }\n"
         "            ?: if (allowEnglishRecommended) englishRecommendedFamilies.firstOrNull { it.id == familyId } else null\n"),
        ("        val family = explicitFamily\n"
         "            ?: displayFamily\n"
         "            ?: legacySelection?.first\n"
         "            ?: families.first { it.id == systemMinchoFamilyId }\n",
         "        val englishFallbackFamily = if (allowEnglishRecommended && explicitFamily == null && displayFamily == null && legacySelection == null) {\n"
         "            englishRecommendedFamilies.firstOrNull {\n"
         "                it.displayName == selectedFont && it.variants.any(ReaderFontVariant::isInstalled)\n"
         "            }\n"
         "        } else null\n"
         "        val family = explicitFamily\n"
         "            ?: displayFamily\n"
         "            ?: legacySelection?.first\n"
         "            ?: englishFallbackFamily\n"
         "            ?: families.first { it.id == systemMinchoFamilyId }\n"),
        ("    fun resolveRenderSpec(\n"
         "        selectedFont: String,\n"
         "        familyId: String? = null,\n"
         "        variantId: String? = null,\n"
         "    ): ReaderFontRenderSpec {\n"
         "        val (family, variant) = resolveFont(selectedFont, familyId, variantId)\n",
         "    fun resolveRenderSpec(\n"
         "        selectedFont: String,\n"
         "        familyId: String? = null,\n"
         "        variantId: String? = null,\n"
         "        allowEnglishRecommended: Boolean = false,\n"
         "    ): ReaderFontRenderSpec {\n"
         "        val (family, variant) = resolveFont(selectedFont, familyId, variantId, allowEnglishRecommended)\n"),
        ("        legacyAliases = readLegacyAliases()\n        return ReaderFontLibraryState(\n",
         "        legacyAliases = readLegacyAliases()\n"
         "        englishRecommendedFamilies = EnglishRecommendedFontCatalog.resolveInstalledFamilies(managedFontsDirectory)\n"
         "        return ReaderFontLibraryState(\n"),
    ],
    FEATURES + "reader/ReaderAppearanceView.kt": [
        ("    modifier: Modifier = Modifier,\n    viewModel: ReaderAppearanceViewModel = hiltViewModel(),\n) {\n",
         "    modifier: Modifier = Modifier,\n    viewModel: ReaderAppearanceViewModel = hiltViewModel(),\n"
         "    isEnglishProfile: Boolean = false,\n    profileId: String = \"\",\n) {\n"),
        ("            fontManager = fontManager,\n            viewModel = viewModel,\n            modifier = Modifier.fillMaxSize().padding(padding).padding(top = 8.dp),\n",
         "            fontManager = fontManager,\n            viewModel = viewModel,\n"
         "            isEnglishProfile = isEnglishProfile,\n            profileId = profileId,\n"
         "            modifier = Modifier.fillMaxSize().padding(padding).padding(top = 8.dp),\n"),
        ("    onDismiss: () -> Unit,\n    viewModel: ReaderAppearanceViewModel = hiltViewModel(),\n) {\n",
         "    onDismiss: () -> Unit,\n    viewModel: ReaderAppearanceViewModel = hiltViewModel(),\n"
         "    isEnglishProfile: Boolean = false,\n    profileId: String = \"\",\n) {\n"),
        ("                fontManager = fontManager,\n                viewModel = viewModel,\n                background = hoshiSurfaces.overlay,\n",
         "                fontManager = fontManager,\n                viewModel = viewModel,\n"
         "                isEnglishProfile = isEnglishProfile,\n                profileId = profileId,\n"
         "                background = hoshiSurfaces.overlay,\n"),
        ("    fontManager: ReaderFontManager,\n    viewModel: ReaderAppearanceViewModel,\n    background: Color = hoshiSurfaces.page,\n",
         "    fontManager: ReaderFontManager,\n    viewModel: ReaderAppearanceViewModel,\n"
         "    isEnglishProfile: Boolean = false,\n    profileId: String = \"\",\n"
         "    background: Color = hoshiSurfaces.page,\n"),
        ("    var fontToDelete by remember { mutableStateOf<ReaderFontFamily?>(null) }\n",
         "    var fontToDelete by remember { mutableStateOf<ReaderFontFamily?>(null) }\n"
         "    LaunchedEffect(profileId) {\n"
         "        if (profileId.isNotEmpty()) viewModel.bindProfile(profileId)\n"
         "    }\n"),
        ("    val (selectedFontFamily, selectedFontVariant) = remember(\n"
         "        fontManager, fontUiState.library.revision,\n"
         "        settings.selectedFont, settings.selectedFontFamilyId, settings.selectedFontVariantId,\n"
         "    ) {\n"
         "        fontManager.resolveFont(\n"
         "            selectedFont = settings.selectedFont,\n"
         "            familyId = settings.selectedFontFamilyId,\n"
         "            variantId = settings.selectedFontVariantId,\n"
         "        )\n"
         "    }\n"
         "    val publisherFont = selectedFontFamily.source == ReaderFontSource.PUBLISHER\n"
         "    val downloadingFamily = fontUiState.download?.let { activeDownload ->\n"
         "        fontUiState.library.families.firstOrNull { it.id == activeDownload.familyId }\n"
         "    }\n"
         "    val downloadingVariant = downloadingFamily?.variants?.firstOrNull {\n"
         "        it.id == fontUiState.download?.variantId\n"
         "    }\n"
         "    LaunchedEffect(fontUiState.selectionToApply) {\n"
         "        val selection = fontUiState.selectionToApply ?: return@LaunchedEffect\n"
         "        val family = fontManager.fontFamilies().firstOrNull { it.id == selection.familyId }\n",
         "    val (selectedFontFamily, selectedFontVariant) = remember(\n"
         "        fontManager, fontUiState.library.revision, isEnglishProfile,\n"
         "        settings.selectedFont, settings.selectedFontFamilyId, settings.selectedFontVariantId,\n"
         "    ) {\n"
         "        fontManager.resolveFont(\n"
         "            selectedFont = settings.selectedFont,\n"
         "            familyId = settings.selectedFontFamilyId,\n"
         "            variantId = settings.selectedFontVariantId,\n"
         "            allowEnglishRecommended = isEnglishProfile,\n"
         "        )\n"
         "    }\n"
         "    val publisherFont = selectedFontFamily.source == ReaderFontSource.PUBLISHER\n"
         "    val downloadingFamily = fontUiState.download?.let { activeDownload ->\n"
         "        fontManager.findFamily(activeDownload.familyId)\n"
         "    }\n"
         "    val downloadingVariant = downloadingFamily?.variants?.firstOrNull {\n"
         "        it.id == fontUiState.download?.variantId\n"
         "    }\n"
         "    LaunchedEffect(fontUiState.selectionToApply, profileId) {\n"
         "        val selection = fontUiState.selectionToApply ?: return@LaunchedEffect\n"
         "        val targetMatches = viewModel.matchesSelectionProfile(profileId)\n"
         "        val family = if (targetMatches) fontManager.findFamily(selection.familyId) else null\n"),
        ("                            ReaderFontFamilyDropdownContent(\n"
         "                                families = fontUiState.library.families,\n"
         "                                activeFamilyId = selectedFontFamily.id,\n"
         "                                rememberedVariants = settings.fontVariantSelections,\n"
         "                                onFamilySelected = { family ->\n"
         "                                    fontMenuExpanded = false\n"
         "                                    val variant = family.preferredVariant(settings.fontVariantSelections[family.id])\n"
         "                                    viewModel.selectVariant(\n"
         "                                        family.id,\n"
         "                                        variant.id,\n"
         "                                        ReaderFontDownloadOrigin.FAMILY,\n"
         "                                    )\n",
         "                            val pickerFamilies = remember(fontManager, fontUiState.library.revision, isEnglishProfile) {\n"
         "                                fontManager.pickerFamilies(isEnglishProfile)\n"
         "                            }\n"
         "                            ReaderFontFamilyDropdownContent(\n"
         "                                families = pickerFamilies,\n"
         "                                activeFamilyId = selectedFontFamily.id,\n"
         "                                rememberedVariants = settings.fontVariantSelections,\n"
         "                                onFamilySelected = { family ->\n"
         "                                    fontMenuExpanded = false\n"
         "                                    val variant = family.preferredVariant(settings.fontVariantSelections[family.id])\n"
         "                                    viewModel.selectVariant(\n"
         "                                        family.id,\n"
         "                                        variant.id,\n"
         "                                        ReaderFontDownloadOrigin.FAMILY,\n"
         "                                        profileId = profileId,\n"
         "                                    )\n"),
        ("                                onVariantSelected = { variant ->\n"
         "                                    fontVariantMenuExpanded = false\n"
         "                                    viewModel.selectVariant(\n"
         "                                        selectedFontFamily.id,\n"
         "                                        variant.id,\n"
         "                                        ReaderFontDownloadOrigin.VARIANT,\n"
         "                                    )\n",
         "                                onVariantSelected = { variant ->\n"
         "                                    fontVariantMenuExpanded = false\n"
         "                                    viewModel.selectVariant(\n"
         "                                        selectedFontFamily.id,\n"
         "                                        variant.id,\n"
         "                                        ReaderFontDownloadOrigin.VARIANT,\n"
         "                                        profileId = profileId,\n"
         "                                    )\n"),
        ("                        if (failedSelection != null) {\n"
         "                            viewModel.selectVariant(\n"
         "                                failedSelection.familyId,\n"
         "                                failedSelection.variantId,\n"
         "                                failedSelection.origin,\n"
         "                            )\n",
         "                        if (failedSelection != null) {\n"
         "                            viewModel.selectVariant(\n"
         "                                failedSelection.familyId,\n"
         "                                failedSelection.variantId,\n"
         "                                failedSelection.origin,\n"
         "                                profileId = profileId,\n"
         "                            )\n"),
    ],
}


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT).decode("utf8")


def source(path):
    return (ROOT / path).read_text(encoding="utf8")


def verify_resources_xml(upstream_xml: str, current_xml: str) -> None:
    """Ensure every upstream <string> and <plurals> resource (attributes, quantities, text) is untouched."""
    def parse_resources(xml_text: str) -> dict[tuple[str, str], str]:
        root = ET.fromstring(xml_text)
        items: dict[tuple[str, str], str] = {}
        for child in root:
            if child.tag not in ("string", "plurals"):
                continue
            name = child.attrib.get("name")
            if not name:
                continue
            items[(child.tag, name)] = ET.tostring(child, encoding="unicode").strip()
        return items

    upstream_items = parse_resources(upstream_xml)
    current_items = parse_resources(current_xml)
    missing_or_changed = [
        f"<{tag} name=\"{name}\">"
        for (tag, name), canonical in upstream_items.items()
        if current_items.get((tag, name)) != canonical
    ]
    if missing_or_changed:
        raise ValueError("Modified or removed upstream string/plurals resources:\n" + "\n".join(missing_or_changed))


def extract_patch_paths(patch_text: str) -> set[str]:
    """Collect every path referenced by a unified/git patch (adds, edits, deletes, renames, copies)."""
    paths: set[str] = set()
    for match in re.finditer(r"^diff --git a/(.+?) b/(.+)$", patch_text, re.M):
        paths.add(match.group(1))
        paths.add(match.group(2))
    for match in re.finditer(r"^(?:--- a/|\+\+\+ b/|rename from |rename to |copy from |copy to )(.+)$", patch_text, re.M):
        candidate = match.group(1).strip()
        if candidate != "/dev/null":
            paths.add(candidate)
    return paths


def verify_hoshidicts_patches(root: Path = ROOT) -> None:
    """Verify all native C++ patches only add English lookup/dispatch and never alter non-English sources."""
    english_only_patches = [
        ("patches/hoshidicts-english.patch", lambda p: p.startswith("src/language/en/")),
        ("patches/english-lookup.patch", lambda p: p == "src/language/en/lookup.cpp"),
    ]
    for rel_path, predicate in english_only_patches:
        patch_text = (root / rel_path).read_text(encoding="utf8")
        touched = extract_patch_paths(patch_text)
        if not touched:
            raise ValueError(f"{rel_path} has no patched files")
        non_en = sorted(p for p in touched if not predicate(p))
        if non_en:
            raise ValueError(f"{rel_path} touches non-English files:\n" + "\n".join(non_en))

    dispatch_patch = (root / "patches/lookup-dispatch.patch").read_text(encoding="utf8")
    dispatch_files = extract_patch_paths(dispatch_patch)
    if not dispatch_files:
        raise ValueError("patches/lookup-dispatch.patch has no patched files")
    allowed_dispatch = {"CMakeLists.txt", "include/hoshidicts/lookup.hpp", "src/lookup.cpp"}
    unexpected_dispatch = dispatch_files - allowed_dispatch
    if unexpected_dispatch:
        raise ValueError("patches/lookup-dispatch.patch touches unexpected files:\n" + "\n".join(sorted(unexpected_dispatch)))
    deleted_lines = [
        line for line in dispatch_patch.splitlines()
        if line.startswith("-") and not line.startswith("--- ")
    ]
    if deleted_lines:
        raise ValueError("patches/lookup-dispatch.patch must be purely additive and never delete existing lines")
    if '+  if (language_.id() == "en") {\n+    return lookup_english(' not in dispatch_patch:
        raise ValueError("patches/lookup-dispatch.patch must guard English lookup behind language_.id() == \"en\"")


def verify():
    ref = source("tools/hsa-base.txt").strip()
    if not re.fullmatch(r"[0-9a-f]{40}", ref):
        raise ValueError("Invalid upstream commit")
    git("merge-base", "--is-ancestor", ref, "HEAD")
    changed = git("diff", "--no-renames", "--ignore-submodules=dirty", "--name-only", ref, "--",
                  "app/src/main", "app/src/test/js/selection.test.mjs", "app/src/test/js/popup.test.mjs",
                  "third_party/hoshidicts-kotlin-bridge").splitlines()
    errors = []
    for path in changed:
        if path in ADAPTERS or path.startswith((FEATURES + "english/", "app/src/main/assets/english/")):
            continue
        if path in STORAGE:
            expected = git("show", ref + ":" + path)
            for old, new in STORAGE[path]:
                if expected.count(old) != 1:
                    raise ValueError("Review changed storage contract: " + path)
                expected = expected.replace(old, new)
            if source(path) == expected:
                continue
        if path in ("app/src/main/res/values/strings.xml", "app/src/main/res/values-zh-rCN/strings.xml"):
            verify_resources_xml(git("show", ref + ":" + path), source(path))
            continue
        errors.append(path)
    if errors:
        raise ValueError("Unexpected HSA differences:\n" + "\n".join(errors))
    verify_hoshidicts_patches(ROOT)
    # These unmodified HSA blocks are inside the shared queue and view model.
    for owner, start, end in [
        ("AnkiRepository", "        val payload = runCatching { AnkiMiningPayload.fromJson", "\n        added\n    }"),
        ("AnkiRepository", "            val selectedDeck = decks.firstOrNull", "\n            current.copy("),
        ("AnkiViewModel", "    val popupSettings: AnkiPopupSettings", "\n}"),
    ]:
        path = FEATURES + "anki/" + owner + ".kt"
        original = git("show", ref + ":" + path)
        begin = original.index(start)
        block = original[begin:original.index(end, begin) + len(end)]
        if source(path).count(block) != 1:
            raise ValueError("Changed original Anki path in " + owner)
    print("Verified HSA originals and shared storage contracts against", ref)


if __name__ == "__main__":
    verify()
