#
# Isoline on the OnePlus 8 (instantnoodle).
#
# The stock Lineage product (device/oneplus/instantnoodle/lineage_instantnoodle.mk)
# plus the Isoline layer, so the device tree stays untouched.
#
# It must be a lineage_* product: lunch then sets LINEAGE_BUILD, which pulls in
# BoardConfigLineage.mk. ro.lineage.device still comes from PRODUCT_DEVICE
# (instantnoodle), only the zip name gets the isoline_instantnoodle suffix.
#

$(call inherit-product, device/oneplus/instantnoodle/lineage_instantnoodle.mk)
$(call inherit-product, vendor/isoline/config/isoline.mk)

PRODUCT_NAME := lineage_isoline_instantnoodle

# Relabels the Qualcomm sensor registry on persist at boot (see the file).
PRODUCT_COPY_FILES += \
    vendor/isoline/rootdir/init.isoline.sensors.rc:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/init/init.isoline.sensors.rc
