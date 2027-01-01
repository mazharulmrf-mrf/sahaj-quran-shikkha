#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
OUT=build
rm -rf "$OUT" assets res/mipmap-*
mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex" assets
cp ../index.html assets/index.html
python3 patch_native_download.py assets/index.html
for d in mdpi hdpi xhdpi xxhdpi xxxhdpi; do
  mkdir -p "res/mipmap-$d"
  base64 -d ic_launcher.png.b64 > "res/mipmap-$d/ic_launcher.png"
  cp "res/mipmap-$d/ic_launcher.png" "res/mipmap-$d/ic_launcher_round.png"
done
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml --java "$OUT/gen" \
  -A assets "$OUT/res.zip"
find src "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 \
  -classpath "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')
(cd "$OUT" && zip -q -j unsigned.apk dex/classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Sahaj Quran Shikkha Debug,O=Private,C=BD" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out "সহজ কুরআন শিক্ষা.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "সহজ কুরআন শিক্ষা.apk"
"$BT/aapt2" dump badging "সহজ কুরআন শিক্ষা.apk"
ls -lh "সহজ কুরআন শিক্ষা.apk"
sha256sum "সহজ কুরআন শিক্ষা.apk"
# GitHub release asset names cannot keep Bengali/spaces, so CI uploads this copy
cp "সহজ কুরআন শিক্ষা.apk" "Sahaj Quran Shikkha.apk"
# Transitional copy for the current workflow; remove after workflow update
cp "সহজ কুরআন শিক্ষা.apk" SahajQuranShikkha-1.0-beta.apk
