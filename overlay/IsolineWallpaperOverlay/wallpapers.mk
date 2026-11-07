# Isoline wallpapers.
#
# The dark/lime one ships as the framework default via IsolineWallpaperOverlay
# (RRO). Cockpit (apps/Cockpit) applies both, following the system theme, so
# they are not copied anywhere else: WallpaperPicker would not list files on
# /product anyway. wallpapers/ keeps the full-size sources made by
# generate_wallpapers.py.

PRODUCT_PACKAGES += \
    IsolineWallpaperOverlay
