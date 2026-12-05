package dev.voirilyn.voirilean

import java.io.InputStream

object Loader {
    const val VOIRILEAN_LOGO = "logo/Voirilean.logo.txt"

    fun getResource(path: String): InputStream? {
        if (path.startsWith("/")) return Loader::class.java.getResource(path)?.openStream()
        return Loader::class.java.getResource("/$path")?.openStream()
    }
}
