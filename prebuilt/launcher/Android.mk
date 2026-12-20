#
# Copyright (C) 2026 The Isoline Project
# SPDX-License-Identifier: Apache-2.0
#
# IsolineLauncher: the home screen, a fork of Omalauncher built with Gradle
# (build-apk.sh, source in apps/IsolineLauncher). The APK is not in git: the module
# exists only when IsolineLauncher.apk is here, so a checkout without it still builds.
#
# It is an ordinary system app, not privileged: Linux runs inside it under the same
# uid, so it holds nothing we would not give any Linux process.
#
# The APK is signed with the Isoline apps key (APK Signature Scheme v2+) and installed
# byte for byte: the usual prebuilt processing would break the signature.
#
LOCAL_PATH := $(call my-dir)

ifneq ($(wildcard $(LOCAL_PATH)/IsolineLauncher.apk),)

ISOLINE_LAUNCHER_APK := $(LOCAL_PATH)/IsolineLauncher.apk
ISOLINE_LAUNCHER_LIBS := $(notdir $(shell unzip -Z1 $(ISOLINE_LAUNCHER_APK) 'lib/arm64-v8a/*.so' 2>/dev/null))

include $(CLEAR_VARS)
LOCAL_MODULE := IsolineLauncher
LOCAL_MODULE_CLASS := APPS
LOCAL_MODULE_SUFFIX := $(COMMON_ANDROID_PACKAGE_SUFFIX)
LOCAL_SRC_FILES := IsolineLauncher.apk
LOCAL_REPLACE_PREBUILT_APK_INSTALLED := $(ISOLINE_LAUNCHER_APK)
LOCAL_CERTIFICATE := PRESIGNED
LOCAL_SYSTEM_EXT_MODULE := true
LOCAL_DEX_PREOPT := false
# Declared by androidx.window in the APK manifest, both optional.
LOCAL_OPTIONAL_USES_LIBRARIES := androidx.window.extensions androidx.window.sidecar
LOCAL_REQUIRED_MODULES := $(addprefix IsolineLauncher-,$(ISOLINE_LAUNCHER_LIBS))
include $(BUILD_PREBUILT)

# Its native libraries are compressed in the APK (extractNativeLibs=true), and the package
# manager never extracts libraries of an app on a system partition: it looks for them in
# <app dir>/lib/<isa>/. proot is exec'd from there, so the build extracts every library.
#
# fs_config gives files under system_ext/app mode 0644, so the ones the app executes go to
# system_ext/bin (0755) instead, each with a symlink in the library directory (Android.bp).
ISOLINE_LAUNCHER_EXECS := libproot.so libproot-loader.so libfastpath.so
ISOLINE_LAUNCHER_LIB_DIR := $(TARGET_OUT_SYSTEM_EXT)/app/IsolineLauncher/lib/arm64

define isoline-launcher-lib
include $$(CLEAR_VARS)
LOCAL_MODULE := IsolineLauncher-$(1)
LOCAL_MODULE_CLASS := ETC
LOCAL_MODULE_STEM := $(1)
ifneq ($(filter $(1),$(ISOLINE_LAUNCHER_EXECS)),)
LOCAL_MODULE_PATH := $$(TARGET_OUT_SYSTEM_EXT)/bin/isoline-launcher
LOCAL_REQUIRED_MODULES := IsolineLauncher-$(1)-link
else
LOCAL_MODULE_PATH := $(ISOLINE_LAUNCHER_LIB_DIR)
endif
ISOLINE_LAUNCHER_LIB := $$(call local-intermediates-dir)/extracted/$(1)
$$(ISOLINE_LAUNCHER_LIB): $$(ISOLINE_LAUNCHER_APK)
	@mkdir -p $$(dir $$@)
	unzip -p $$< lib/arm64-v8a/$(1) > $$@
LOCAL_PREBUILT_MODULE_FILE := $$(ISOLINE_LAUNCHER_LIB)
include $$(BUILD_PREBUILT)
endef
$(foreach lib,$(ISOLINE_LAUNCHER_LIBS),$(eval $(call isoline-launcher-lib,$(lib))))

ISOLINE_LAUNCHER_LIB :=
ISOLINE_LAUNCHER_LIBS :=
ISOLINE_LAUNCHER_APK :=
else ifneq ($(filter IsolineLauncher,$(PRODUCT_PACKAGES)),)
# The product's only home screen: stop here rather than build an image without one.
$(error $(LOCAL_PATH)/IsolineLauncher.apk is missing: run build-apk.sh there)
endif
