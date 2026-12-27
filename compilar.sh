#!/bin/sh
# Compila el APK con las herramientas libres de Ubuntu/Debian:
#   apt install default-jdk aapt apksigner zipalign dalvik-exchange android-sdk-platform-23
set -e
cd "$(dirname "$0")"
J=/usr/lib/android-sdk/platforms/android-23/android.jar; M=app/src/main; S=salida
rm -rf $S; mkdir -p $S/clases
aapt2 compile --dir $M/res -o $S/res.zip
aapt2 link -I $J -A $M/assets --manifest $M/AndroidManifest.xml --min-sdk-version 23 --target-sdk-version 34 ${VERSION_CODIGO:+--replace-version --version-code $VERSION_CODIGO --version-name 1.$VERSION_CODIGO} -o $S/base.apk $S/res.zip
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -bootclasspath $J -d $S/clases $M/java/mx/visor/dvr/*.java
dalvik-exchange --dex --min-sdk-version=23 --output=$S/classes.dex $S/clases
(cd $S && zip -q base.apk classes.dex)
zipalign -f 4 $S/base.apk $S/alineado.apk
# FIRMA_CLAVE: contrasena de firma.jks
: "${FIRMA_CLAVE:?Falta FIRMA_CLAVE, ver README.md}"; export FIRMA_CLAVE
if [ ! -f firma.jks ]; then echo "Falta firma.jks: ver README.md" >&2; exit 1; fi
apksigner sign --ks firma.jks --ks-pass env:FIRMA_CLAVE --out $S/VisorDVR.apk $S/alineado.apk
rm -f $S/base.apk $S/alineado.apk $S/VisorDVR.apk.idsig
