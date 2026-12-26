package io.easebeam.companion.platform

expect fun performHaptic()
expect fun currentEpochSec(): Long
expect fun currentEpochMs(): Long
expect fun defaultDeviceName(): String
internal expect fun <T> withLogLock(block: () -> T): T
expect fun exportDiagLog(extraSummary: String): Result<String>
