package org.isoline.monitor

import android.os.Build

/**
 * Marketing name and core names of the SoCs Isoline runs on. sysfs only exposes cpufreq
 * policies, so the names come from a small table keyed by the board name
 * (ro.product.board). Unknown SoCs get generic cluster names and no SoC suffix.
 */
data class SocInfo(
    val name: String?,
    val coreNames: Map<ClusterName, String> = emptyMap(),
) {
    companion object {
        private val KNOWN =
            mapOf(
                "kona" to
                    SocInfo(
                        "Snapdragon 865",
                        mapOf(
                            ClusterName.PRIME to "A77",
                            ClusterName.BIG to "A77",
                            ClusterName.LITTLE to "A55",
                        ),
                    ),
                "exynos9810" to
                    SocInfo(
                        "Exynos 9810",
                        mapOf(ClusterName.BIG to "M3", ClusterName.LITTLE to "A55"),
                    ),
            )

        val current: SocInfo by lazy {
            KNOWN[Build.BOARD.lowercase()]
                ?: SocInfo(Build.SOC_MODEL.takeUnless { it.isBlank() || it == Build.UNKNOWN })
        }
    }
}
