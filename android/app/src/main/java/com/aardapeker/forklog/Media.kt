package com.aardapeker.forklog

/** Pure rules of what's exposed and how it's grouped (no Android imports, so it is unit-tested). */
object Media {
    /** Equal by key only, so "WhatsApp" and "whatsapp" folders are one source. */
    class Source(val key: String, val label: String) {
        override fun equals(other: Any?) = other is Source && other.key == key
        override fun hashCode() = key.hashCode()
        override fun toString() = label
    }

    /** The only top folders the PC can ever see. */
    val ROOTS = listOf("DCIM/", "Pictures/", "Movies/", "Download/", "Documents/", "Android/media/")

    private val ROOT_LABELS = mapOf("Download" to "Downloads", "Pictures" to "Pictures", "Movies" to "Movies", "Documents" to "Documents")
    private val MEDIA_ROOTS = setOf("DCIM", "Pictures", "Movies")

    private val SCREENSHOTS = Source("screenshots", "Screenshots")
    private val CAMERA = Source("camera", "Camera")

    private fun parts(relativePath: String?): List<String>? {
        val parts = relativePath?.trim('/')?.split('/')?.filter { it.isNotEmpty() } ?: return null
        if (parts.isEmpty() || parts.any { it.startsWith(".") || it.equals("Private", ignoreCase = true) }) return null
        return parts
    }

    /**
     * Names (lowercase) of the folders apps really save media into: Android/media/<pkg>/<App>/ and
     * DCIM|Pictures|Movies/<App>/. A Download or Documents subfolder counts as an app only if it's one of these,
     * so "Download/Telegram" joins Telegram but a folder you unzipped stays under Downloads.
     */
    fun appFolders(relativePaths: Iterable<String?>): Set<String> = relativePaths.mapNotNullTo(HashSet()) { path ->
        val p = parts(path) ?: return@mapNotNullTo null
        when {
            p[0] == "Android" && p.size >= 4 && p[1] == "media" -> p[3].lowercase()
            p[0] in MEDIA_ROOTS && p.size >= 2 && p[1] != "Camera" && !p[1].equals("Screenshots", ignoreCase = true) -> p[1].lowercase()
            else -> null
        }
    }

    /**
     * Groups a MediaStore RELATIVE_PATH by the app that saved it, with no fixed app list:
     * Android/media/<pkg>/<AppFolder>/… and DCIM|Pictures|Movies/<AppFolder>/… → AppFolder;
     * Download|Documents/<AppFolder>/… → AppFolder only when it's in [apps]. Null = not exposed.
     */
    fun sourceOf(relativePath: String?, apps: Set<String> = emptySet()): Source? {
        val parts = parts(relativePath) ?: return null
        return when (val root = parts[0]) {
            "Android" -> {
                if (parts.size < 3 || parts[1] != "media") return null
                val label = parts.getOrNull(3) ?: parts[2].substringAfterLast('.').replaceFirstChar { it.uppercase() }
                app(label)
            }
            "DCIM", "Pictures", "Movies", "Download", "Documents" -> {
                val sub = parts.getOrNull(1)
                when {
                    root == "DCIM" && (sub == null || sub == "Camera") -> CAMERA
                    sub == null -> Source(root.lowercase(), ROOT_LABELS.getValue(root))
                    sub.equals("Screenshots", ignoreCase = true) -> SCREENSHOTS
                    root in MEDIA_ROOTS || sub.lowercase() in apps -> app(sub)
                    else -> Source(root.lowercase(), ROOT_LABELS.getValue(root))
                }
            }
            else -> null
        }
    }

    /** The nicer spelling of two labels for one source: one with capitals ("WhatsApp" over "whatsapp"). */
    fun betterLabel(a: String, b: String) = if (a == a.lowercase() && b != b.lowercase()) b else a

    private fun app(label: String) = Source("app:" + label.lowercase(), label)

    private val DOCS = setOf(
        "application/pdf", "application/msword", "application/rtf", "application/epub+zip",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.ms-powerpoint", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.oasis.opendocument.text", "application/vnd.oasis.opendocument.spreadsheet",
        "application/vnd.oasis.opendocument.presentation", "text/plain", "text/csv",
        "application/zip", "application/x-7z-compressed", "application/vnd.rar", "application/x-rar-compressed",
        "application/vnd.android.package-archive",
    )
    val TYPES = listOf("image", "video", "audio", "doc")

    fun typeOf(mime: String?): String? = when {
        mime == null -> null
        mime.startsWith("image/") -> "image"
        mime.startsWith("video/") -> "video"
        mime.startsWith("audio/") -> "audio"
        mime in DOCS -> "doc"
        else -> null
    }

    /** SQL for MediaStore: (clause, args) matching one type, or all exposed types. */
    fun typeSql(type: String?): Pair<String, List<String>> = when (type) {
        "image", "video", "audio" -> "mime_type LIKE ?" to listOf("$type/%")
        "doc" -> "mime_type IN (${DOCS.joinToString(",") { "?" }})" to DOCS.toList()
        else -> "(mime_type LIKE 'image/%' OR mime_type LIKE 'video/%' OR mime_type LIKE 'audio/%' OR mime_type IN (${DOCS.joinToString(",") { "?" }}))" to DOCS.toList()
    }

    val rootSql: String = ROOTS.joinToString(" OR ", "(", ")") { "relative_path LIKE '$it%'" }

    /** An upload's name with every folder part, control and reserved character removed. */
    fun safeName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val clean = base.filter { !it.isISOControl() && it !in "<>:\"|?*" }.trimStart('.', ' ').trimEnd(' ', '.').take(120)
        return clean.ifEmpty { "file" }
    }
}
