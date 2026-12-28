# Visor DVR para Android y Google TV

Muestra en el teléfono o la tele las cámaras de un DVR Dahua en la misma red,
en vivo y grabadas (calendario y línea de tiempo).
Guarda varios DVR y se conecta al que encuentre en la red, empezando por el último usado.

Cada cambio en `main` genera el APK y lo publica en **Releases**. El más nuevo siempre está en:

https://github.com/ismaelivangmail/visordvr/releases/latest/download/VisorDVR.apk

Al abrirse, la app consulta aquí si hay una versión nueva y ofrece instalarla.
Por eso las versiones se publican como `v1.N`, con N igual al `versionCode`.

## Firma

La firma no va en el repositorio. En *Settings > Secrets and variables > Actions* deben existir:

- `FIRMA_BASE64`: el archivo `firma.jks` en base64
- `FIRMA_CLAVE`: su contraseña

Hay que usar siempre la misma firma para poder actualizar la app sin desinstalarla.

## Compilar en Ubuntu o Debian

    sudo apt install default-jdk aapt apksigner zipalign dalvik-exchange android-sdk-platform-23
    FIRMA_CLAVE=... sh compilar.sh

Necesita `firma.jks` en esta carpeta.
