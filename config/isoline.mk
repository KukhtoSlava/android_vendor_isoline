#
# Isoline common configuration, device independent.
#

ISOLINE_VERSION := 0.1

PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.isoline.version=$(ISOLINE_VERSION)

$(call inherit-product, vendor/isoline/config/themes.mk)

# Cockpit inside Launcher3QuickStep needs READ_WALLPAPER_INTERNAL (step 04).
PRODUCT_PACKAGES += \
    privapp-permissions-isoline-launcher.xml
