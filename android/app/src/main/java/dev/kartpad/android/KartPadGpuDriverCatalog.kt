package dev.kartpad.android

/**
 * Pure GPU-aware curation and compatibility guidance for AdrenoTools Vulkan driver downloads
 * (#104, #301, #304). Kept free of Android framework types so every rule runs on the host JVM.
 */
internal object KartPadGpuDriverCatalog {
    data class SourceSpec(
        val id: String,
        val title: String,
        val description: String,
        val repository: String,
    )

    data class CuratedSource(
        val source: SourceSpec,
        val badge: String?,
        val recommended: Boolean,
    ) {
        val label: String
            get() = buildString {
                append(source.title)
                if (!badge.isNullOrBlank()) append("  [").append(badge).append("]")
                append('\n').append(source.description)
            }
    }

    data class ReleaseAsset(
        val name: String,
        val releaseTitle: String,
        val date: String,
        val url: String,
    )

    data class CuratedAsset(
        val asset: ReleaseAsset,
        val badge: String?,
        val warning: String?,
        val priority: Int,
    ) {
        val label: String
            get() = buildString {
                append(asset.name)
                if (!badge.isNullOrBlank()) append("\n").append(badge)
                if (!warning.isNullOrBlank()) append("\n").append(warning)
                append('\n').append(asset.releaseTitle)
                if (asset.date.isNotBlank()) append(" · ").append(asset.date)
            }
    }

    const val SOURCE_MR_PURPLE = "mrpurple"
    const val SOURCE_K11MCH1 = "k11mch1"
    const val SOURCE_WHITEBELYASH = "whitebelyash"
    const val SOURCE_WEAB_CHAN = "weabchan"

    val RESERVED_DRIVER_NAMES: Set<String> = setOf(
        ".",
        "..",
        "hooks",
        "starts",
        "selected-driver",
        "last-status",
        "runs-now-notice-shown",
    )

    private val SAFE_FOLDER_NAME_PATTERN = Regex("^[A-Za-z0-9._-]{1,128}$")

    val ALLOWED_DOWNLOAD_HOSTS: Set<String> = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "codeload.github.com",
        "raw.githubusercontent.com",
    )

    fun isSafeFolderName(name: String): Boolean {
        if (name.isEmpty() || name.length > 128) return false
        if ('/' in name || '\\' in name || '\u0000' in name) return false
        if (name == "." || name == ".." || name == ".staging" || name in RESERVED_DRIVER_NAMES) return false
        return SAFE_FOLDER_NAME_PATTERN.matches(name)
    }

    fun sanitizeFolderName(rawName: String): String {
        val base = rawName.replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trim('_', '.')
            .take(120)
            .trim('_', '.')
            .ifBlank { "driver" }
        val candidate = if (base in RESERVED_DRIVER_NAMES ||
            base.lowercase(java.util.Locale.ROOT) in RESERVED_DRIVER_NAMES ||
            !isSafeFolderName(base)
        ) {
            "$base-driver"
        } else {
            base
        }
        return if (isSafeFolderName(candidate)) candidate else "driver"
    }

    fun isAllowedDownloadUrl(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        return isAllowedDownloadUri(uri)
    }

    fun isAllowedDownloadUri(uri: java.net.URI): Boolean {
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.rawUserInfo != null || uri.port != -1) return false
        val host = uri.host?.lowercase(java.util.Locale.ROOT) ?: return false
        return host in ALLOWED_DOWNLOAD_HOSTS
    }

    val defaultSources: List<SourceSpec> = listOf(
        SourceSpec(
            SOURCE_MR_PURPLE,
            "Mr. Purple's Turnip",
            "Turnip T builds; T30 draws every character on a Galaxy S24 Ultra",
            "MrPurple666/purple-turnip",
        ),
        SourceSpec(
            SOURCE_K11MCH1,
            "Turnip and Qualcomm (K11MCH1)",
            "Turnip builds plus newer Qualcomm drivers (confirmed on Adreno 619)",
            "K11MCH1/AdrenoToolsDrivers",
        ),
        SourceSpec(
            SOURCE_WHITEBELYASH,
            "Mainline and Stable Turnip (whitebelyash)",
            "Recent Mesa Turnip, including older Adreno 6xx",
            "whitebelyash/freedreno_turnip-CI",
        ),
        SourceSpec(
            SOURCE_WEAB_CHAN,
            "Turnip CI (Weab-chan)",
            "Automatic Mesa Turnip builds",
            "Weab-chan/freedreno_turnip-CI",
        ),
    )

    /** Ranks driver sources for the detected GPU, surfacing confirmed sources first. */
    fun curateSources(
        gpu: KartPadPhoneAdvice.Gpu?,
        sources: List<SourceSpec> = defaultSources,
    ): List<CuratedSource> {
        val adreno = gpu?.let { KartPadPhoneAdvice.adrenoModel(it.renderer) }
        val build = if (adreno != null) KartPadPhoneAdvice.qualcommBuild(gpu.version) else null
        return sources.mapIndexed { index, source ->
            val (badge, recommended, rank) = when {
                adreno != null && adreno in 700..799 && source.id == SOURCE_MR_PURPLE ->
                    Triple("Recommended for Adreno $adreno", true, 0)
                adreno != null && adreno in 710..729 && source.id == SOURCE_K11MCH1 ->
                    Triple("Good for Adreno $adreno (a710/a720)", true, 1)
                adreno != null && adreno in 700..799 && build != null && build >= 762 && source.id == SOURCE_K11MCH1 ->
                    Triple("Good alternative", false, 1)
                adreno != null && adreno in 600..699 && source.id == SOURCE_K11MCH1 ->
                    Triple("Recommended for Adreno $adreno", true, 0)
                adreno != null && adreno >= 800 && source.id == SOURCE_K11MCH1 ->
                    Triple("Experimental on Adreno $adreno", false, 1)
                adreno != null && adreno in 600..799 && build != null && build >= 762 && source.id == SOURCE_WHITEBELYASH ->
                    Triple("Good alternative", false, 2)
                else -> Triple(null, false, 10 + index)
            }
            rank to CuratedSource(source, badge, recommended)
        }.sortedBy { it.first }.map { it.second }
    }

    /**
     * Badges and orders GitHub release `.zip` assets for the detected Adreno generation,
     * highlighting confirmed builds and warning on known-freezing builds (#104, #301).
     */
    fun curateAssets(
        gpu: KartPadPhoneAdvice.Gpu?,
        sourceId: String,
        assets: List<ReleaseAsset>,
    ): List<CuratedAsset> {
        val adreno = gpu?.let { KartPadPhoneAdvice.adrenoModel(it.renderer) }
        return assets.mapIndexed { index, asset ->
            val hay = "${asset.name} ${asset.releaseTitle}".lowercase()
            var badge: String? = null
            var warning: String? = null
            var priority = 1

            when {
                adreno != null && adreno in 700..799 -> {
                    when {
                        sourceId == SOURCE_MR_PURPLE && Regex("""\bt30\b|t30[^0-9]""").containsMatchIn(hay) -> {
                            badge = "★ Confirmed on Galaxy S24 Ultra (Adreno 750)"
                            priority = 0
                        }
                        Regex("""\bv?32\b|turnip[_-]?v?32|r32\b""").containsMatchIn(hay) &&
                            sourceId != SOURCE_MR_PURPLE -> {
                            warning = "⚠ Mainline Turnip v32 froze on Galaxy S24 Ultra (#104)"
                            priority = 2
                        }
                        hay.contains("a6xx") && !hay.contains("a7xx") -> {
                            warning = "⚠ Built for Adreno 6xx, not Adreno $adreno"
                            priority = 2
                        }
                        hay.contains("a8xx") && !hay.contains("a7xx") -> {
                            warning = "⚠ Built for Adreno 8xx, not Adreno $adreno"
                            priority = 2
                        }
                        adreno in 710..729 && sourceId == SOURCE_K11MCH1 &&
                            (hay.contains("a720") || hay.contains("a710") || hay.contains("turnip")) -> {
                            badge = "★ Good match for Adreno $adreno"
                            priority = 0
                        }
                    }
                }
                adreno != null && adreno in 600..699 -> {
                    when {
                        hay.contains("a7xx") && !hay.contains("a6xx") -> {
                            warning = "⚠ Built for Adreno 7xx, not Adreno $adreno"
                            priority = 2
                        }
                        hay.contains("a8xx") && !hay.contains("a6xx") -> {
                            warning = "⚠ Built for Adreno 8xx, not Adreno $adreno"
                            priority = 2
                        }
                        sourceId == SOURCE_K11MCH1 && hay.contains("turnip") -> {
                            badge = "★ Good match for Adreno $adreno"
                            priority = 0
                        }
                        hay.contains("a6xx") -> {
                            badge = "★ Built for Adreno 6xx"
                            priority = 0
                        }
                    }
                }
                adreno != null && adreno >= 800 -> {
                    warning = "⚠ Adreno 8xx custom drivers are experimental; phone's driver is recommended"
                    priority = 2
                }
            }
            Triple(priority, index, CuratedAsset(asset, badge, warning, priority))
        }.sortedWith(compareBy<Triple<Int, Int, CuratedAsset>> { it.first }.thenBy { it.second })
            .map { it.third }
    }

    /** Builds a concise status header for the GPU Driver dialog. */
    fun headerSummary(
        gpu: KartPadPhoneAdvice.Gpu?,
        selectedDriverName: String?,
        loadProblem: String?,
    ): String {
        val advice = KartPadPhoneAdvice.advise(gpu, selectedDriverName)
        val activeLine = when {
            selectedDriverName == null -> "Active: Phone's driver"
            loadProblem != null -> "Active: Phone's driver ($selectedDriverName didn't load: $loadProblem)"
            else -> "Active: $selectedDriverName"
        }
        return "${advice.gpuLabel}\n$activeLine"
    }
}
