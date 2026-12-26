package io.easebeam.companion

import io.easebeam.companion.contract.InstallerEntryPoint
import io.easebeam.companion.contract.StoreGuidedInstallerEntryPoint

fun provideFlavorInstaller(): InstallerEntryPoint = StoreGuidedInstallerEntryPoint
