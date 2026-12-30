package com.aardapeker.forklog

/** Pure rules of what's exposed and how it's grouped (no Android imports, so it is unit-tested). */
object Media {
    data class Source(val key: String, val label: String)

    /** The only top folders the PC can ever see. */
    val ROOTS = listOf("DCIM/", "Pictures/", "Movies/", "Download/", "Documents/", "Android/media/")

    private val ROOT_LABELS = mapOf("Download" to "Downloads", "Pictures" to "Pictures", "Movies" to "Movies", "Documents" to "Documents")

    private val SCREENSHOTS = Source("screenshots", "Screenshots")
    private val CAMERA = Source("camera", "Camera")

    /**
     * Groups a MediaStore RELATIVE_PATH by the app that saved it, with no fixed app list:
     * Android/media/<pkg>/<AppFolder>/… → AppFolder; Pictures|Movies|Download|Documents|DCIM/<AppFolder>/… → AppFolder,
     * so the same app's files in several folders share one filter. Null = not exposed.
     */
    fun sourceOf(relativePath: String?): Source? {
        val parts = relativePath?.trim('/')?.split('/')?.filter { it.isNotEmpty() } ?: return null
        if (parts.isEmpty() || parts.any { it.startsWith(".") || it.equals("Private", ignoreCase = true) }) return null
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
                    else -> app(sub)
                }
            }
            else -> null
        }
    }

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
