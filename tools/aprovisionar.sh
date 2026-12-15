#!/usr/bin/env bash
#
# Aprovisionamiento de las W1: la app como propietaria del dispositivo (device owner).
# Dos usos (encargos del 12 y del 15-dic-2026):
#   - por tandas desde un PC con un hub, en paralelo (10-20 unidades a la vez);
#   - en la Raspberry de descarga (Debian 13, adb de Debian), una unidad cada vez,
#     sin interacción, cuando se conecta una W1 nueva (decisión del usuario, 15-dic).
#
# Por unidad, en este orden (cada paso para la unidad si falla; las demás siguen):
#   0. comprobar que es una W1 (MODELOS, si se da);
#   1. comprobar que no tiene cuentas (salvo la de contactos de fábrica, ver abajo) ni
#      otro device owner: si no, el rol se rechaza;
#   2. instalar el APK (adb install -r: sobre la app existente, sin borrar datos);
#   3. activar el servicio de accesibilidad (teclas físicas con la pantalla apagada);
#   4. conceder los permisos (la app también lo hace sola al ser propietaria);
#   5. dpm set-device-owner;
#   6. opcional, ALTA=1 y solo con debug: alta de identidad contra el IAM
#      (tools/alta-bodycam-iam.sh). Con release el alta va por el teléfono;
#   6b. escribir /sdcard/FalconOne/upload.conf con las direcciones de Nexus (BASE_URL y
#      API_URL). Sin él la unidad no sube, no entra con placa y PIN, no avisa del SOS y
#      no se actualiza; y con un release, tras el paso 7 ya no hay adb para ponerlo.
#      Sin token: en release solo valen el del teléfono y el de la sesión propia;
#   7. abrir la app: aplica las políticas. CON UN APK RELEASE ESTO CIERRA ADB en la
#      unidad. Con un APK debug, adb sigue abierto.
#
# Antes de tocar ninguna unidad se comprueba la FIRMA del APK: tiene que ser la de
# falconone-release.jks (FIRMA). Hace falta apksigner (Debian: `apt install apksigner`;
# Windows: build-tools del SDK, APKSIGNER=.../apksigner.bat). Con un APK debug, FIRMA=no.
#
# Uso:
#   tools/aprovisionar.sh RUTA.apk [SERIE ...]
#   APK=RUTA.apk [SERIES="A B"] [ALTA=1] [FIRMA=no] [MODELOS="X Y"] [REGISTRO=dir] tools/aprovisionar.sh
#   Sin series: todas las de `adb devices` en estado device.
#
# Códigos de salida (con una sola unidad, el de esa unidad; con varias, 0 si todas
# quedan bien y 1 si alguna falla, con el detalle en el CSV):
#   0  preparada (release: adb ya cerrado por la app)
#   2  uso: falta el APK o no existe
#   3  no hay ninguna unidad por adb
#   4  firma del APK incorrecta, o no se puede comprobar (falta apksigner)
#   5  no es una W1 (modelo fuera de MODELOS)
#   10 tiene cuentas que no son de fábrica
#   11 ya tiene otro device owner
#   12 falló la instalación
#   13 no se pudo poner el device owner
#   14 falló el alta (ALTA=1), o ALTA=1 con un release
#   15 no se pudo escribir upload.conf
#   16 la app no arrancó
#
# Resultado: una línea por unidad en REGISTRO/aprovisionamiento-AAAAMMDD-HHMMSS.csv
# (serie, bwc, depurable, resultado, código, detalle) y un log por unidad.
#
# ANTES DE UNA TANDA CON RELEASE: probarla en UNA unidad (que arranca, graba, sube y se
# actualiza desde Nexus). En release no hay adb: si la app no arranca, solo se
# recupera la unidad con un borrado desde recovery.
#
# Recuperación de una unidad (ver DEVLOG 12-dic):
#   debug   tools/kiosco.sh soltar   → renuncia al rol, no borra nada.
#   release actualización desde Nexus con una versión que corrija el fallo (se instala
#           sola); si la app no arranca, borrado desde recovery (pierde identidad y
#           evidencia sin subir) y volver a aprovisionar.
#
set -uo pipefail

ADB=${ADB:-adb}
APKSIGNER=${APKSIGNER:-apksigner}
PKG=com.falconone.bodycamserver
ADMIN="$PKG/.FalconDeviceAdmin"
MAIN="$PKG/.MainActivity"
ACCESIBILIDAD="$PKG/.ButtonAccessibilityService"
if [ -z "${APK:-}" ] && [ $# -gt 0 ]; then APK=$1; shift; fi
APK=${APK:-}
SERIES=${SERIES:-$*}
ALTA=${ALTA:-0}
# SHA-256 del certificado de falconone-release.jks (CN=FalconOne). «no» = no comprobar.
FIRMA=${FIRMA:-ddc59fd453bc3500886c824be4707750d9d876ed88a5dbc708457591f45e57ba}
# ro.product.model admitidos, separados por espacios. Vacío = no se comprueba.
MODELOS=${MODELOS:-}
# Nexus de producción (confirmadas por Nexus el 15-dic). Se pueden cambiar para otro entorno.
BASE_URL=${BASE_URL:-https://nexus.aeriaone.com/files/}
API_URL=${API_URL:-https://nexus.aeriaone.com/api/}
REGISTRO=${REGISTRO:-.}
# Dueña de la cuenta de contactos de fábrica (ver el paso 1).
CONTACTOS=com.android.contacts
PERMISOS="android.permission.CAMERA android.permission.RECORD_AUDIO android.permission.ACCESS_FINE_LOCATION android.permission.READ_PHONE_STATE android.permission.READ_EXTERNAL_STORAGE android.permission.WRITE_EXTERNAL_STORAGE"

DIR="$REGISTRO/aprovisionamiento-$(date +%Y%m%d-%H%M%S)"
CSV="$DIR.csv"

[ -n "$APK" ] && [ -f "$APK" ] || { echo "Falta el APK: tools/aprovisionar.sh RUTA.apk [SERIE ...]" >&2; exit 2; }

# ── Firma del APK, antes de tocar ninguna unidad ──────────────────────────────
if [ "$FIRMA" != "no" ]; then
    command -v "$APKSIGNER" >/dev/null 2>&1 \
        || { echo "Falta apksigner para comprobar la firma (apt install apksigner, o FIRMA=no con debug)." >&2; exit 4; }
    certs=$("$APKSIGNER" verify --print-certs "$APK" 2>&1) \
        || { echo "El APK no pasa apksigner verify:" >&2; echo "$certs" >&2; exit 4; }
    huellas=$(echo "$certs" | grep -Eio 'certificate SHA-256 digest: [0-9a-f]{64}' | awk '{print tolower($NF)}' | sort -u)
    [ "$huellas" = "$FIRMA" ] \
        || { echo "Firma del APK incorrecta: «${huellas:-ninguna}», se esperaba $FIRMA." >&2; exit 4; }
    echo "Firma del APK: falconone-release (ok)"
fi

[ -n "$SERIES" ] || SERIES=$("$ADB" devices | awk '$2 == "device" { print $1 }')
[ -n "$SERIES" ] || { echo "No hay unidades por adb." >&2; exit 3; }

una() {
    local s=$1 log="$DIR/$1.log" bwc="" depurable="?"
    a() { "$ADB" -s "$s" "$@"; }
    fin() { echo "$s,$bwc,$depurable,$1,$2,$3" >> "$CSV"; echo "$2" > "$DIR/$s.rc"; echo "[$s] $1 ($2) $3"; }
    {
        echo "== $s $(date)"
        [ "$(a get-state 2>/dev/null | tr -d '')" = device ] || { fin FALLO 3 "la unidad no responde por adb (¿llave de la Pi sin aceptar?)"; return; }
        if [ -n "$MODELOS" ]; then
            local modelo
            modelo=$(a shell getprop ro.product.model | tr -d '\r')
            case " $MODELOS " in
                *" $modelo "*) ;;
                *) fin FALLO 5 "modelo «$modelo» no es una W1"; return ;;
            esac
        fi
        # Cuentas: la W1 trae de fábrica la cuenta local de contactos de Unisoc
        # (sprd.com.android.account.*). Basta para que Android rechace el rol, así
        # que se esconde un momento su app (Contactos) y se devuelve tras el paso 5.
        # No se borra nada. Cualquier OTRA cuenta para la unidad.
        local otras
        otras=$(a shell dumpsys account | grep "Account {" | grep -vc "type=sprd.com.android.account")
        [ "$otras" = "0" ] || { fin FALLO 10 "tiene $otras cuenta(s) que no son de fábrica"; return; }
        if a shell dumpsys device_policy | grep -qi "Device Owner"; then
            a shell dumpsys device_policy | grep -qi "$PKG" || { fin FALLO 11 "ya tiene otro device owner"; return; }
        fi

        a install -r "$APK" || { fin FALLO 12 "install"; return; }
        a shell dumpsys package "$PKG" | grep -q "DEBUGGABLE" && depurable=si || depurable=no

        a shell settings put secure enabled_accessibility_services "$ACCESIBILIDAD"
        a shell settings put secure accessibility_enabled 1
        for p in $PERMISOS; do a shell pm grant "$PKG" "$p" 2>/dev/null; done

        if ! a shell dumpsys device_policy | grep -qi "$PKG"; then
            local sprd
            sprd=$(a shell dumpsys account | grep -c "type=sprd.com.android.account")
            [ "$sprd" = "0" ] || a shell pm uninstall -k --user 0 "$CONTACTOS"
            a shell dpm set-device-owner "$ADMIN"
            local r=$?
            [ "$sprd" = "0" ] || a shell cmd package install-existing "$CONTACTOS"
            [ $r -eq 0 ] || { fin FALLO 13 "set-device-owner"; return; }
        fi
        a shell dumpsys device_policy | grep -qi "$PKG" || { fin FALLO 13 "rol no aplicado"; return; }

        if [ "$ALTA" = "1" ] && [ "$depurable" = no ]; then
            # alta-bodycam-iam.sh necesita run-as y órdenes por adb que solo existen en
            # debug. Con release, el alta se hace después con el teléfono.
            fin FALLO 14 "ALTA=1 no sirve con un APK release: dar de alta con el teléfono (rol puesto, adb abierto)"; return
        fi
        if [ "$ALTA" = "1" ]; then
            bash "$(dirname "$0")/alta-bodycam-iam.sh" "$s" || { fin FALLO 14 "alta IAM (rol puesto, adb abierto)"; return; }
        fi
        # run-as solo existe en debug; con release el BWC se ve en la pantalla o en Nexus.
        bwc=$(a shell run-as "$PKG" cat shared_prefs/aeria_bwc_identity.xml 2>/dev/null | grep -o 'BWC-[0-9A-F]*' | head -1)
        [ -n "$bwc" ] || bwc="(sin alta o release)"

        a shell "mkdir -p /sdcard/FalconOne && printf 'base_url=%s\napi_url=%s\n' '$BASE_URL' '$API_URL' > /sdcard/FalconOne/upload.conf"
        a shell cat /sdcard/FalconOne/upload.conf | tr -d '\r' | grep -qx "api_url=$API_URL" \
            || { fin FALLO 15 "upload.conf no escrito (rol puesto, adb abierto)"; return; }

        # Último paso: con release, al abrirse la app cierra adb (puede cortar esta
        # misma orden: solo cuenta como fallo un error explícito de am).
        local arranque
        arranque=$(a shell am start -n "$MAIN" 2>&1 | tr -d '\r')
        echo "$arranque"
        if echo "$arranque" | grep -qi "^Error"; then fin FALLO 16 "la app no arrancó"; return; fi
        fin OK 0 "$([ "$depurable" = no ] && echo 'adb cerrado por la app' || echo 'debug: adb abierto')"
    } >> "$log" 2>&1
    tail -1 "$log"
}

mkdir -p "$DIR"
echo "serie,bwc,depurable,resultado,codigo,detalle" > "$CSV"
echo "APK: $APK"
echo "Unidades: $(echo $SERIES | wc -w)"
for s in $SERIES; do una "$s" & done
wait
echo
echo "Resumen ($CSV):"
column -s, -t < "$CSV" 2>/dev/null || cat "$CSV"
echo
echo "OK: $(grep -c ',OK,' "$CSV")  FALLO: $(grep -c ',FALLO,' "$CSV")"

# Código de salida: el de la unidad si es una; si son varias, 1 si alguna falla.
n=$(echo $SERIES | wc -w)
if [ "$n" -eq 1 ]; then
    rc=$(cat "$DIR/$SERIES.rc" 2>/dev/null || echo 1)
    exit "$rc"
fi
grep -q ',FALLO,' "$CSV" && exit 1
exit 0
