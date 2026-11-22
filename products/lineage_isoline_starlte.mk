#
# Isoline on the Samsung Galaxy S9 (starlte, SM-G960F, Exynos 9810).
#
# The stock Lineage product (device/samsung/starlte/lineage_starlte.mk) plus the
# Isoline layer, as for the OnePlus 8 (lineage_isoline_instantnoodle.mk): the device
# tree stays untouched, it must be a lineage_* product (LINEAGE_BUILD).
#

$(call inherit-product, device/samsung/starlte/lineage_starlte.mk)
$(call inherit-product, vendor/isoline/config/isoline.mk)

PRODUCT_NAME := lineage_isoline_starlte
