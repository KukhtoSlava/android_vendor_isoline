#
# Isoline common configuration, device independent.
#

ISOLINE_VERSION := 0.1

PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.isoline.version=$(ISOLINE_VERSION)

$(call inherit-product, vendor/isoline/config/themes.mk)

# Boot animation (step 23): made by vendor/isoline/bootanimation/generate.py, which also
# writes bootanimation.mk with TARGET_BOOTANIMATION; Lineage's bootanimation.zip module
# then copies it instead of generating its own (vendor/lineage/bootanimation). Not a module
# of our own: overrides would not remove Lineage's install rule for the same file.
include vendor/isoline/bootanimation/bootanimation.mk

# No OTA updates (step 24): Isoline has no update server. The overlay hides
# Settings > System > System update and overrides Lineage's Updater app.
PRODUCT_PACKAGES += \
    IsolineNoUpdaterOverlay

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

# Car mode (step 14): the car screen app; CarMapService lives in the SystemUI fork.
# Step 15: the framework starts the car screen as the car dock in car mode.
# Step 16: the navigation bar's car mode icons (enabled by the app with car mode).
PRODUCT_PACKAGES += \
    CarMode \
    IsolineCarModeOverlay \
    IsolineCarModeNavIconsOverlay \
    privapp-permissions-isoline-carmode.xml \
    sysconfig-isoline-carmode.xml

# TaskView lab (car mode experiment, step 13). Off by default: the server part
# lives in experiments/taskviewlab/systemui and must be put into the SystemUI fork
# first (experiments/taskviewlab/enable.sh). Then build with ISOLINE_TASKVIEW_LAB=true.
ifeq ($(ISOLINE_TASKVIEW_LAB),true)
PRODUCT_PACKAGES_DEBUG += \
    TaskViewLab
endif
