package dev.voirilyn.voirilean.config

import kotlinx.serialization.Serializable

@Serializable
data class LocalExecutorConfig(
    val enabled: Boolean = true,
    val allowDiagnostic: Boolean = true,
    val allowAcceptance: Boolean = true,
    val preferRemoteForDiagnostic: Boolean = true,
    val label: String = "中央服务器 (Central)",
)

val localExecutorConfig: LocalExecutorConfig get() = ConfigLoader.central.localExecutor
