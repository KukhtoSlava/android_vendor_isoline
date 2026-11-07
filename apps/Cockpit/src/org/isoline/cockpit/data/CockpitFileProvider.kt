package org.isoline.cockpit.data

import androidx.core.content.FileProvider

/**
 * Launcher3 already declares androidx FileProvider in this APK, and the manifest
 * merger allows only one declaration per class, so Cockpit needs its own subclass.
 */
class CockpitFileProvider : FileProvider()
