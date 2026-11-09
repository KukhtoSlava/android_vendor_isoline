#
# Isoline common configuration, device independent.
#

ISOLINE_VERSION := 0.1

PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.isoline.version=$(ISOLINE_VERSION)

$(call inherit-product, vendor/isoline/config/themes.mk)

# Isoline device monitor: UI, sampling and storage (steps 08, 09).
PRODUCT_PACKAGES += \
    IsolineMonitor

# Pre-grant the monitor's revocable runtime notification permission on first boot.
PRODUCT_PACKAGES += \
    default-permissions-isoline-monitor.xml

# CPU load service for the monitor (step 11): a lazy C++ AIDL service and its
# SELinux policy (system_ext, private).
PRODUCT_PACKAGES += \
    isoline_cpuload

SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += \
    vendor/isoline/sepolicy/private

# Cockpit inside Launcher3QuickStep needs READ_WALLPAPER_INTERNAL (step 04).
PRODUCT_PACKAGES += \
    privapp-permissions-isoline-launcher.xml
