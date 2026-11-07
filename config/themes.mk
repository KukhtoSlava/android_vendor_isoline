#
# Isoline theme: fixed "acid" palette + wallpapers.
# Inherited by config/isoline.mk. Self-contained: needs nothing else from
# vendor/isoline, so it can be dropped into any LineageOS product.
#
# See docs/steps/03-theme.md for how the theme works and why it is built this way.
#

# Fixed "acid" firmware-wide theme: replaces Monet/dynamic color.
#   IsolineColorsOverlay       - static RRO on "android": pink-on-white (light) / lime-on-black (dark)
#   IsolineDisableMonetOverlay - static RRO on SystemUI: flag_monet=false so the fabricated
#                                  dynamic-color overlays don't overwrite the palette at runtime
PRODUCT_PACKAGES += \
    IsolineColorsOverlay \
    IsolineDisableMonetOverlay

# Wallpaper: dark/lime as the framework default.
$(call inherit-product, vendor/isoline/overlay/IsolineWallpaperOverlay/wallpapers.mk)
