package android.content

import java.io.File
import java.util.Properties

/** Stand-in for Android's SharedPreferences, kept in a small .properties file. */
class SharedPreferences(private val file: File) {

    private val values = Properties()

    init {
        if (file.exists()) runCatching { file.inputStream().use(values::load) }
    }

    val all: Map<String, Any?> get() = synchronized(values) { values.entries.associate { it.key.toString() to it.value } }

    fun getString(key: String, default: String?): String? = synchronized(values) { values.getProperty(key) ?: default }
    fun getInt(key: String, default: Int): Int = getString(key, null)?.toIntOrNull() ?: default
    fun getBoolean(key: String, default: Boolean): Boolean = getString(key, null)?.toBooleanStrictOrNull() ?: default

    fun edit() = Editor()

    inner class Editor {
        private val changes = LinkedHashMap<String, String?>()

        fun putString(key: String, value: String?) = apply { changes[key] = value }
        fun putInt(key: String, value: Int) = apply { changes[key] = value.toString() }
        fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value.toString() }
        fun remove(key: String) = apply { changes[key] = null }

        fun apply() = synchronized(values) {
            changes.forEach { (key, value) -> if (value == null) values.remove(key) else values.setProperty(key, value) }
            // Written beside the real file and moved over it, so a crash mid-write cannot empty it.
            // Losing this file would make the PC look like a brand-new receiver to the iPhone.
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            temp.outputStream().use { values.store(it, null) }
            java.nio.file.Files.move(
                temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
            Unit
        }
    }
}
