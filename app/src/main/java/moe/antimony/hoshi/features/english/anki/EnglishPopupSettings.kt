package moe.antimony.hoshi.features.anki

import moe.antimony.hoshi.dictionary.DictionaryCategory

internal val AnkiUiState.englishPopupSettings: EnglishAnkiPopupSettings
    get() {
        val backendAvailable = when (settings.backendKind) {
            AnkiBackendKind.AnkiDroid -> isAnkiDroidAvailable
            AnkiBackendKind.AnkiConnect -> settings.ankiConnectEndpoint() != null
        }
        var usesSelection = false
        var usesSelectedGlossary = false
        var usesSelectedSense = false
        val formats = settings.cardFormats.map { format ->
            val noteType = format.noteTypeIn(availableNoteTypes)
            val first = noteType?.fields?.firstOrNull()?.let(format.fieldMappings::get).orEmpty()
            usesSelection = usesSelection || PopupSelectionToken in first
            usesSelectedSense = usesSelectedSense || (dictionaryLanguageId == "en" && first.referencesSelectedSense())
            usesSelectedGlossary = usesSelectedGlossary || first.referencesSelectedGlossary()
            val mappings = noteType?.let(format.fieldMappings::activeAnkiFieldMappings) ?: format.fieldMappings
            val audio = mappings.values.handlebarUsage("{audio}", settings)
            EnglishAnkiPopupFormat(
                id = format.id,
                icon = format.icon,
                isValid = backendAvailable && first.isNotBlank() && format.deckIn(availableDecks) != null,
                needsAudio = audio.direct,
                selectionFallbackNeedsAudio = audio.selectionFallback,
                glossaryFallbackNeedsAudio = audio.glossaryFallback,
                definitions = if (dictionaryLanguageId == "en") {
                    val inputs = (mappings.values + format.tags).definitionInputs(settings)
                    if (settings.backendKind == AnkiBackendKind.AnkiDroid && '{' !in format.tags &&
                        noteType?.hasStandardEnglishPages(mappings) == true
                    ) {
                        val activeOrder = termDictionaries.orEmpty()
                            .filter { it.category != DictionaryCategory.Exclude }
                            .map { it.name }
                        inputs.copy(
                            directBudget = LapisPreviewCharacterBudget,
                            firstDictionary = activeOrder.firstOrNull(),
                            dictionaryOrder = activeOrder,
                        )
                    } else inputs
                } else null,
            )
        }
        return EnglishAnkiPopupSettings(
            formats = formats,
            isBackendAvailable = backendAvailable,
            useAnkiConnect = settings.backendKind == AnkiBackendKind.AnkiConnect,
            selectionPreview = if (usesSelection) settings.popupSelectionTextFallback.previewInput() else AnkiPreviewInput.None,
            glossaryPreview = if (usesSelectedGlossary) settings.selectedGlossaryFallback.previewInput() else AnkiPreviewInput.None,
            usesSelectedGlossary = usesSelectedGlossary,
            usesSelectedSense = usesSelectedSense,
            allowDupes = settings.allowDupes,
            preventAccidentalDuplicates = settings.allowDupes && settings.preventAccidentalDuplicates,
            compactGlossaries = settings.compactGlossaries,
            disableShowNotes = settings.disableShowNotes,
            excludedDictionaries = excludedDictionaries,
        )
    }
