#
# Copyright (C) 2026 The Isoline Project
# SPDX-License-Identifier: Apache-2.0
#
# Third-party apps preinstalled in Isoline. The APKs are put here by hand and
# are not in git (.gitignore, for now): each module exists only when its APK is present,
# so a checkout without them still builds. Make, not Soong: an android_app_import with a
# missing apk would fail the whole build.
#
# The APKs are installed byte for byte (LOCAL_REPLACE_PREBUILT_APK_INSTALLED): they are
# signed by their developers with APK Signature Scheme v2+, and the usual prebuilt
# processing (uncompressing libraries/dex, aligning) would break that signature, so the
# apps could neither install nor take upstream updates.
#
LOCAL_PATH := $(call my-dir)

# Organic Maps (GitHub "web" release, app.organicmaps.web, signed by Organic Maps).
ifneq ($(wildcard $(LOCAL_PATH)/OrganicMaps.apk),)
include $(CLEAR_VARS)
LOCAL_MODULE := OrganicMaps
LOCAL_MODULE_CLASS := APPS
LOCAL_MODULE_SUFFIX := $(COMMON_ANDROID_PACKAGE_SUFFIX)
LOCAL_SRC_FILES := OrganicMaps.apk
LOCAL_REPLACE_PREBUILT_APK_INSTALLED := $(LOCAL_PATH)/OrganicMaps.apk
LOCAL_CERTIFICATE := PRESIGNED
LOCAL_PRODUCT_MODULE := true
LOCAL_DEX_PREOPT := false
# <uses-library android:required="false"> in the manifest; the build checks the list.
LOCAL_OPTIONAL_USES_LIBRARIES := androidx.window.extensions androidx.window.sidecar
LOCAL_REQUIRED_MODULES := OrganicMaps-lib
include $(BUILD_PREBUILT)

# Its native library is compressed in the APK (extractNativeLibs=true), and the package
# manager never extracts libraries of an app on a system partition: it looks for them in
# <app dir>/lib/<isa>/. So the build extracts it there.
include $(CLEAR_VARS)
LOCAL_MODULE := OrganicMaps-lib
LOCAL_MODULE_CLASS := ETC
LOCAL_MODULE_STEM := liborganicmaps.so
LOCAL_MODULE_PATH := $(TARGET_OUT_PRODUCT)/app/OrganicMaps/lib/arm64
OM_LIB := $(call local-intermediates-dir)/extracted/liborganicmaps.so
$(OM_LIB): $(LOCAL_PATH)/OrganicMaps.apk
	@mkdir -p $(dir $@)
	unzip -p $< lib/arm64-v8a/liborganicmaps.so > $@
LOCAL_PREBUILT_MODULE_FILE := $(OM_LIB)
include $(BUILD_PREBUILT)
OM_LIB :=
endif

# Firefox (archive.mozilla.org fenix release, arm64-v8a, org.mozilla.firefox, signed by
# Mozilla, certificate SHA-256 a78b62a5...319b04), the default browser. Cromite, the one
# before it, fails claude.ai's browser check ("Couldn't verify your browser"), so agent
# logins never finish there. Mozilla's distribution policy for unaltered Firefox
# (mozilla.org/about/partnerships/distribution): unmodified, the latest stable release, free
# of charge, and on Android an update channel: Google Play, which Isoline gets from GApps.
ifneq ($(wildcard $(LOCAL_PATH)/Firefox.apk),)
FIREFOX_LIBS := $(notdir $(filter lib/arm64-v8a/%.so,$(shell unzip -Z1 $(LOCAL_PATH)/Firefox.apk)))

include $(CLEAR_VARS)
LOCAL_MODULE := Firefox
LOCAL_MODULE_CLASS := APPS
LOCAL_MODULE_SUFFIX := $(COMMON_ANDROID_PACKAGE_SUFFIX)
LOCAL_SRC_FILES := Firefox.apk
LOCAL_REPLACE_PREBUILT_APK_INSTALLED := $(LOCAL_PATH)/Firefox.apk
LOCAL_CERTIFICATE := PRESIGNED
LOCAL_PRODUCT_MODULE := true
LOCAL_DEX_PREOPT := false
LOCAL_OPTIONAL_USES_LIBRARIES := android.car androidx.window.extensions androidx.window.sidecar
LOCAL_REQUIRED_MODULES := $(addprefix Firefox-,$(FIREFOX_LIBS))
include $(BUILD_PREBUILT)

# Its native libraries are compressed in the APK (extractNativeLibs=true), like Organic
# Maps' above: each one is extracted to <app dir>/lib/arm64/.
define firefox-lib
include $$(CLEAR_VARS)
LOCAL_MODULE := Firefox-$(1)
LOCAL_MODULE_CLASS := ETC
LOCAL_MODULE_STEM := $(1)
LOCAL_MODULE_PATH := $$(TARGET_OUT_PRODUCT)/app/Firefox/lib/arm64
FIREFOX_LIB := $$(call local-intermediates-dir)/extracted/$(1)
$$(FIREFOX_LIB): $(LOCAL_PATH)/Firefox.apk
	@mkdir -p $$(dir $$@)
	unzip -p $$< lib/arm64-v8a/$(1) > $$@
LOCAL_PREBUILT_MODULE_FILE := $$(FIREFOX_LIB)
include $$(BUILD_PREBUILT)
endef
$(foreach lib,$(FIREFOX_LIBS),$(eval $(call firefox-lib,$(lib))))
FIREFOX_LIB :=
FIREFOX_LIBS :=
endif
