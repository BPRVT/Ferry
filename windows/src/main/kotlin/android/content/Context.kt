package android.content

import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import java.io.File

/** Stand-in for Android's Context: where settings live, and the two system services Ferry asks for. */
class Context(val dataDir: File) {

    val contentResolver = ContentResolver()

    private val preferences = HashMap<String, SharedPreferences>()
    private val nsdManager by lazy { NsdManager() }
    private val connectivityManager by lazy { ConnectivityManager() }

    @Suppress("UNUSED_PARAMETER")
    fun getSharedPreferences(name: String, mode: Int): SharedPreferences = synchronized(preferences) {
        preferences.getOrPut(name) { SharedPreferences(File(dataDir, "$name.properties")) }
    }

    fun getSystemService(name: String): Any? = when (name) {
        NSD_SERVICE -> nsdManager
        CONNECTIVITY_SERVICE -> connectivityManager
        else -> null
    }

    companion object {
        const val MODE_PRIVATE = 0
        const val NSD_SERVICE = "servicediscovery"
        const val CONNECTIVITY_SERVICE = "connectivity"
    }
}

class ContentResolver
