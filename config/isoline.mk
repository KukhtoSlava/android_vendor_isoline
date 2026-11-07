#
# Isoline common configuration, device independent.
#

ISOLINE_VERSION := 0.1

PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.isoline.version=$(ISOLINE_VERSION)

$(call inherit-product, vendor/isoline/config/themes.mk)
