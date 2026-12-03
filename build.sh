#!/usr/bin/env bash
# Build G2 Fan Curve without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
#
#   ./build.sh [full|basic|both]          (default: both)  -> dist/
#
#   basic -> G2FanCurve-<ver>.apk           targetSdk 35, installs normally; Retroid's Fan tile is the switch
#   full  -> G2FanCurve-<ver>-full-adb.apk  targetSdk 22: own tile, Stop restores Smart, charger/boot take-over.
#                                           Needs adb to install (see README).
#
# Needs: Android SDK with build-tools (any recent) and platforms/android-35, and a JDK 17+.
#   ANDROID_HOME / ANDROID_SDK_ROOT   SDK location (default: the usual Android Studio location)
#   JAVA_HOME                         JDK (default: java on PATH, then Android Studio's bundled JBR)
#   BUILD_TOOLS=36.0.0                build-tools version (default: newest installed)
# Signing (default: a throwaway debug key in build-keys/, created on first use):
#   KEYSTORE=/path/release.jks KEY_ALIAS=... KEYSTORE_PASS=... [KEY_PASS=...]
# Other:
#   DEBUGGABLE=true                   mark the APK debuggable (lets `adb shell run-as` read the app's log)
#   PACKAGE=...                       build under another application id (e.g. side-by-side testing)
#   APPNAME=...                       launcher label (default: G2 Care)
set -euo pipefail
cd "$(dirname "$0")"

VCODE=7
VNAME=0.5.1
PACKAGE=${PACKAGE:-io.github.drakfix.g2fancurve}
APPNAME=${APPNAME:-G2 Care}        # launcher label (no & or / in it: it goes through sed)
DEBUGGABLE=${DEBUGGABLE:-false}
OUT=dist
WORK=build

# --- locate tools -------------------------------------------------------------------------------
winpath() { if command -v cygpath > /dev/null 2>&1; then cygpath -m "$1"; else echo "$1"; fi; }
EXE=""; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) EXE=.exe;; esac

SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$SDK" ]; then
  for d in "${LOCALAPPDATA:-}/Android/Sdk" "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
    [ -d "$d" ] && { SDK=$d; break; }
  done
fi
[ -n "$SDK" ] && [ -d "$SDK" ] || { echo "Android SDK not found: set ANDROID_HOME" >&2; exit 1; }
SDK=$(winpath "$SDK")
BT=$SDK/build-tools/${BUILD_TOOLS:-$(ls "$SDK/build-tools" | sort -V | tail -1)}
JAR=$SDK/platforms/android-35/android.jar
[ -f "$JAR" ] || { echo "Missing $JAR: install 'Android SDK Platform 35'" >&2; exit 1; }

if [ -n "${JAVA_HOME:-}" ]; then JBIN=$(winpath "$JAVA_HOME")/bin
elif command -v javac > /dev/null 2>&1; then JBIN=$(dirname "$(command -v javac)")
else
  for d in "C:/Program Files/Android/Android Studio/jbr" "/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
           "/opt/android-studio/jbr"; do [ -d "$d" ] && { JBIN=$d/bin; break; }; done
fi
[ -n "${JBIN:-}" ] || { echo "JDK not found: set JAVA_HOME" >&2; exit 1; }

# --- signing ------------------------------------------------------------------------------------
if [ -n "${KEYSTORE:-}" ]; then
  KS=$(winpath "$KEYSTORE"); KS_ALIAS=${KEY_ALIAS:?set KEY_ALIAS}; KS_PASS=${KEYSTORE_PASS:?set KEYSTORE_PASS}
  K_PASS=${KEY_PASS:-$KS_PASS}
  echo "Signing with release key $KS ($KS_ALIAS)"
else
  KS=build-keys/debug.jks; KS_ALIAS=debug; KS_PASS=android; K_PASS=android
  if [ ! -f $KS ]; then
    mkdir -p build-keys
    "$JBIN/keytool$EXE" -genkeypair -keystore $KS -storepass $KS_PASS -keypass $K_PASS -alias $KS_ALIAS \
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=G2 Fan Curve debug"
  fi
  echo "Signing with the local debug key (set KEYSTORE for release builds)"
fi

# --- compile (same code for both builds; it checks its own targetSdk at runtime) ---------------
rm -rf $WORK && mkdir -p $WORK/classes $WORK/dex $OUT
"$BT/aapt2$EXE" compile --dir app/res -o $WORK/res.zip
"$JBIN/javac$EXE" --release 17 -Xlint:-options -classpath "$JAR" -d $WORK/classes $(find app/src -name '*.java')
"$JBIN/java$EXE" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 34 --lib "$JAR" \
    --output $WORK/dex $(find $WORK/classes -name '*.class')

build_flavor() {   # flavor minSdk targetSdk outname
  local f=$1 W=$WORK/$1 sfx=""
  if [ "$f" = full ]; then sfx=-full; fi
  mkdir -p $W
  sed -e "s/@APPNAME@/$APPNAME/; s/@PACKAGE@/$PACKAGE/; s/@VCODE@/$VCODE/; s/@VNAME@/$VNAME$sfx/; s/@DEBUGGABLE@/$DEBUGGABLE/" \
      -e "s/@MINSDK@/$2/; s/@TARGETSDK@/$3/" app/AndroidManifest.xml > $W/AndroidManifest.xml
  if [ "$f" = basic ]; then sed -i.bak '/<!-- FULL-ONLY -->/,/<!-- \/FULL-ONLY -->/d' $W/AndroidManifest.xml; fi
  "$BT/aapt2$EXE" link --manifest $W/AndroidManifest.xml -I "$JAR" -o $W/base.apk $WORK/res.zip
  cp $WORK/dex/classes.dex $W/
  (cd $W && "$JBIN/jar$EXE" --update --no-manifest --file base.apk classes.dex)
  "$BT/zipalign$EXE" -f -p 4 $W/base.apk $W/aligned.apk
  "$JBIN/java$EXE" -jar "$BT/lib/apksigner.jar" sign --ks "$KS" --ks-key-alias "$KS_ALIAS" \
      --ks-pass env:KS_PASS --key-pass env:K_PASS --out $OUT/$4 $W/aligned.apk
  rm -f $OUT/$4.idsig
  "$JBIN/java$EXE" -jar "$BT/lib/apksigner.jar" verify $OUT/$4
}
export KS_PASS K_PASS

case "${1:-both}" in
  full)  build_flavor full 22 22 G2FanCurve-$VNAME-full-adb.apk ;;
  basic) build_flavor basic 34 35 G2FanCurve-$VNAME.apk ;;
  both)  build_flavor full 22 22 G2FanCurve-$VNAME-full-adb.apk
         build_flavor basic 34 35 G2FanCurve-$VNAME.apk ;;
  *) echo "usage: build.sh [full|basic|both]" >&2; exit 1 ;;
esac
ls -l $OUT/*.apk
