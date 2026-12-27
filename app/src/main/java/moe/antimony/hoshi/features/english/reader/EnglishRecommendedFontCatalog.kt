package moe.antimony.hoshi.features.reader

import java.io.File

/**
 * Curated English reading fonts pinned to [ReaderRemoteFontFile.GOOGLE_FONTS_COMMIT].
 *
 * Kept strictly isolated from upstream [ReaderRecommendedFontCatalog] so Japanese/Chinese/Korean
 * font pickers, dictionary CSS font menus, and legacy user-imported font resolution remain
 * unchanged.
 *
 * Variants intentionally leave [ReaderFontVariant.variationSettings] empty while supplying
 * [ReaderRemoteFontFile.variableWeightRange], allowing CSS `font-weight` to drive weight selection
 * without freezing bold (`<b>`/`<strong>`) inheritance or optical sizing (`opsz`).
 */
internal object EnglishRecommendedFontCatalog {
    val families: List<ReaderFontFamily> by lazy {
        listOf(
            variableFamily(
                slug = "literata",
                name = "Literata",
                category = ReaderFontCategory.SERIF,
                variants = listOf(
                    named(200, "ExtraLight"), named(300, "Light"), named(400, "Regular"),
                    named(500, "Medium"), named(600, "SemiBold"), named(700, "Bold"),
                    named(800, "ExtraBold"), named(900, "Black"),
                ),
                path = "ofl/literata/Literata[opsz,wght].ttf",
                fileName = "Literata-opsz-wght.ttf",
                size = 955_132,
                sha256 = "b41138c9373112f32abb589cc22e8674b06ed4048b0c513be922bdd26f274440",
                range = 200..900,
            ),
            variableFamily(
                slug = "sourceserif4",
                name = "Source Serif 4",
                category = ReaderFontCategory.SERIF,
                variants = listOf(
                    named(200, "ExtraLight"), named(300, "Light"), named(400, "Regular"),
                    named(500, "Medium"), named(600, "SemiBold"), named(700, "Bold"),
                    named(800, "ExtraBold"), named(900, "Black"),
                ),
                path = "ofl/sourceserif4/SourceSerif4[opsz,wght].ttf",
                fileName = "SourceSerif4-opsz-wght.ttf",
                size = 1_209_508,
                sha256 = "97b2d4da6e3cb494b5a1e66ae176914d852ccabef49e0c02c0df25f3e39aca0b",
                range = 200..900,
            ),
            variableFamily(
                slug = "newsreader",
                name = "Newsreader",
                category = ReaderFontCategory.SERIF,
                variants = listOf(
                    named(200, "ExtraLight"), named(300, "Light"), named(400, "Regular"),
                    named(500, "Medium"), named(600, "SemiBold"), named(700, "Bold"),
                    named(800, "ExtraBold"),
                ),
                path = "ofl/newsreader/Newsreader[opsz,wght].ttf",
                fileName = "Newsreader-opsz-wght.ttf",
                size = 451_664,
                sha256 = "8a08d13f8a6c0d51be379a60af84f945f65369a67e509ee3c3bdcc421254d7c1",
                range = 200..800,
            ),
            variableFamily(
                slug = "ebgaramond",
                name = "EB Garamond",
                category = ReaderFontCategory.SERIF,
                variants = listOf(
                    named(400, "Regular"), named(500, "Medium"), named(600, "SemiBold"),
                    named(700, "Bold"), named(800, "ExtraBold"),
                ),
                path = "ofl/ebgaramond/EBGaramond[wght].ttf",
                fileName = "EBGaramond-wght.ttf",
                size = 851_176,
                sha256 = "ef9512f92f6d579e5dc75af59a5a4b1b8b47d2eda89e00b954d44520e5369027",
                range = 400..800,
            ),
            variableFamily(
                slug = "inter",
                name = "Inter",
                category = ReaderFontCategory.SANS_SERIF,
                variants = listOf(
                    named(100, "Thin"), named(200, "ExtraLight"), named(300, "Light"),
                    named(400, "Regular"), named(500, "Medium"), named(600, "SemiBold"),
                    named(700, "Bold"), named(800, "ExtraBold"), named(900, "Black"),
                ),
                path = "ofl/inter/Inter[opsz,wght].ttf",
                fileName = "Inter-opsz-wght.ttf",
                size = 876_576,
                sha256 = "29160a80ff49ddcab2c97711247e08b1fab27a484a329ce8b813d820dc559031",
                range = 100..900,
            ),
            variableFamily(
                slug = "atkinsonhyperlegiblenext",
                name = "Atkinson Hyperlegible Next",
                category = ReaderFontCategory.SANS_SERIF,
                variants = listOf(
                    named(200, "ExtraLight"), named(300, "Light"), named(400, "Regular"),
                    named(500, "Medium"), named(600, "SemiBold"), named(700, "Bold"),
                    named(800, "ExtraBold"),
                ),
                path = "ofl/atkinsonhyperlegiblenext/AtkinsonHyperlegibleNext[wght].ttf",
                fileName = "AtkinsonHyperlegibleNext-wght.ttf",
                size = 114_552,
                sha256 = "5a455d1cfa099b601ab70751bb9673e8fe1854dc4500c80e1a220d0d75e31745",
                range = 200..800,
            ),
        )
    }

    internal fun resolveInstalledFamilies(managedFontsDirectory: File): List<ReaderFontFamily> {
        val verifiedFiles = families
            .flatMap(ReaderFontFamily::variants)
            .mapNotNull(ReaderFontVariant::remoteFile)
            .distinctBy(ReaderRemoteFontFile::fileName)
            .associateWith { remote ->
                File(managedFontsDirectory, remote.fileName).takeIf { file ->
                    file.isFile &&
                        file.length() == remote.expectedSize &&
                        file.sha256File().equals(remote.sha256, ignoreCase = true)
                }
            }
        return families.map { family ->
            family.copy(
                variants = family.variants.map { variant ->
                    val remote = requireNotNull(variant.remoteFile)
                    variant.copy(localFile = verifiedFiles[remote])
                },
            )
        }
    }

    internal fun pickerFamilies(
        baseFamilies: List<ReaderFontFamily>,
        englishFamilies: List<ReaderFontFamily>,
        isEnglish: Boolean,
    ): List<ReaderFontFamily> {
        if (!isEnglish) return baseFamilies
        val nonRecommended = baseFamilies.filterNot { it.source == ReaderFontSource.RECOMMENDED }
        val publisherAndSystem = nonRecommended.filter {
            it.source == ReaderFontSource.PUBLISHER || it.source == ReaderFontSource.SYSTEM
        }
        val imported = nonRecommended.filter { it.source == ReaderFontSource.USER }
        return publisherAndSystem + englishFamilies + imported
    }

    private fun named(weight: Int, displayName: String) =
        ReaderRecommendedVariantMetadata(weight, displayName)

    private fun variableFamily(
        slug: String,
        name: String,
        category: ReaderFontCategory,
        variants: List<ReaderRecommendedVariantMetadata>,
        path: String,
        fileName: String,
        size: Long,
        sha256: String,
        range: IntRange,
    ): ReaderFontFamily {
        val remote = ReaderRemoteFontFile(path, fileName, size, sha256, range)
        return ReaderFontFamily(
            id = "recommended:en-$slug",
            displayName = name,
            cssFamily = "hoshi-font-recommended-en-$slug",
            source = ReaderFontSource.RECOMMENDED,
            category = category,
            variants = variants.map { variant ->
                variant.toReaderFontVariant(
                    remoteFile = remote,
                    variationSettings = emptyMap(),
                )
            },
        )
    }
}
