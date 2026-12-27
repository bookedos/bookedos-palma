#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# The Palma's setup welcome overlay (device/palma/welcome; frames by the shared source's tools/setup-welcome/gen_setup_welcome.py): its layout names the setup app's own ids, styles and
# attributes, so it is linked against the pinned setup app (-I) under package id 0x80 (the app holds 0x7f).
#   sh tools/palma_welcome.sh        -> downloads/palma-overlays/BooxOsLineageSetupWizardWelcome.apk
set -eu
cd "$(dirname "$0")/.."
JAVA_HOME=${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}; export JAVA_HOME; PATH="$JAVA_HOME/bin:$PATH"
SDK=$HOME/Library/Android/sdk
AAPT2=$(ls -1 $SDK/build-tools/*/aapt2 | tail -1); ZIPALIGN=$(ls -1 $SDK/build-tools/*/zipalign | tail -1)
APKSIGNER=$(ls -1 $SDK/build-tools/*/apksigner | tail -1); JAR=$(ls -1 $SDK/platforms/android-3*/android.jar | tail -1)
KEY=$HOME/.android/debug.keystore
SUW=downloads/suw/LineageSetupWizard.public-link.apk   # link-only: the pinned setup app (pulled from the image) with every
#   resource marked public by the shared source's tools/setup-welcome/arsc_public.py, so the layout may name its private attributes
OUT=downloads/palma-overlays; B=$OUT/build-welcome; rm -rf $B; mkdir -p $B
"$AAPT2" compile --dir device/palma/welcome/res -o $B/res.zip
"$AAPT2" link -o $B/unsigned.apk --manifest device/palma/welcome/AndroidManifest.xml -I "$JAR" -I $SUW --package-id 0x80 --min-sdk-version 30 --target-sdk-version 36 $B/res.zip
"$ZIPALIGN" -f 4 $B/unsigned.apk $B/aligned.apk
"$APKSIGNER" sign --ks "$KEY" --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out $OUT/BooxOsLineageSetupWizardWelcome.apk $B/aligned.apk
echo "built $OUT/BooxOsLineageSetupWizardWelcome.apk $(shasum -a 256 $OUT/BooxOsLineageSetupWizardWelcome.apk | cut -c1-16)"
