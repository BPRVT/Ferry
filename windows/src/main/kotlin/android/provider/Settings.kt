package android.provider

import android.content.ContentResolver

/** Only the device name is ever read from here. The app sets it before the receiver starts. */
object Settings {
    @Volatile var deviceName: String? = null

    object Global {
        @Suppress("UNUSED_PARAMETER")
        fun getString(resolver: ContentResolver, key: String): String? = deviceName
    }

    object Secure {
        @Suppress("UNUSED_PARAMETER")
        fun getString(resolver: ContentResolver, key: String): String? = null
    }
}
