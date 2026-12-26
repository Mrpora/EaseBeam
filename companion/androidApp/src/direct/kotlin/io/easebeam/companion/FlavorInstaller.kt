package io.easebeam.companion

import io.easebeam.companion.contract.InstallerEntryPoint
import io.easebeam.companion.installer.AdbInstallerEntryPoint

fun provideFlavorInstaller(): InstallerEntryPoint = AdbInstallerEntryPoint()
