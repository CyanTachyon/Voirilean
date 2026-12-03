package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable

@Serializable
enum class Permission {
    USER,
    ADMIN;

    fun isAdmin(): Boolean = this == ADMIN
}
