#
# Copyright (C) 2026 The Isoline Project
# SPDX-License-Identifier: Apache-2.0
#
# Third-party apps preinstalled in Isoline (step 28). The APKs are put here by hand and
# are not in git (.gitignore, for now): each module exists only when its APK is present,
# so a checkout without them still builds. Make, not Soong: an android_app_import with a
# missing apk would fail the whole build. Versions and sources: docs/steps/28-preinstalled-apps.md.
#
# Both APKs are installed byte for byte (LOCAL_REPLACE_PREBUILT_APK_INSTALLED): they are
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

# Aurora Store, "preload" flavour (GitLab release, signed by Aurora OSS): the build for
# ROMs, privileged, so it installs and updates apps without a prompt for each one. Its
# native libraries are stored uncompressed (extractNativeLibs=false) and load from the APK.
ifneq ($(wildcard $(LOCAL_PATH)/AuroraStore.apk),)
include $(CLEAR_VARS)
LOCAL_MODULE := AuroraStore
LOCAL_MODULE_CLASS := APPS
LOCAL_MODULE_SUFFIX := $(COMMON_ANDROID_PACKAGE_SUFFIX)
LOCAL_SRC_FILES := AuroraStore.apk
LOCAL_REPLACE_PREBUILT_APK_INSTALLED := $(LOCAL_PATH)/AuroraStore.apk
LOCAL_CERTIFICATE := PRESIGNED
LOCAL_PRODUCT_MODULE := true
LOCAL_PRIVILEGED_MODULE := true
LOCAL_DEX_PREOPT := false
LOCAL_OPTIONAL_USES_LIBRARIES := androidx.window.extensions androidx.window.sidecar
LOCAL_REQUIRED_MODULES := privapp-permissions-isoline-aurora.xml
include $(BUILD_PREBUILT)
endif
