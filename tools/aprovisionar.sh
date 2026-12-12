#!/usr/bin/env bash
#
# Aprovisionamiento por tandas de las W1 (encargo del 12-dic-2026): la app como
# propietaria del dispositivo (device owner) en todas las unidades conectadas por
# USB, en paralelo. Pensado para un hub con 10-20 unidades: ~100 en una tarde.
#
# Por unidad, en este orden (cada paso para la unidad si falla; las demás siguen):
#   1. comprobar que no tiene cuentas (salvo la de contactos de fábrica, ver abajo) ni
#      otro device owner: si no, el rol se rechaza;
#   2. instalar el APK (adb install -r: sobre la app existente, sin borrar datos);
#   3. activar el servicio de accesibilidad (teclas físicas con la pantalla apagada);
#   4. conceder los permisos (la app también lo hace sola al ser propietaria);
#   5. dpm set-device-owner;
#   6. opcional, ALTA=1: alta de identidad contra el IAM (tools/alta-bodycam-iam.sh).
#      Va ANTES del paso 7 porque necesita adb;
#   7. abrir la app: aplica las políticas. CON UN APK RELEASE ESTO CIERRA ADB en la
#      unidad, que es el «cerrar la depuración» del encargo. Con un APK debug, adb
#      sigue abierto.
#
# Uso:
#   APK=app/build/outputs/apk/release/app-release.apk tools/aprovisionar.sh
#   APK=... ALTA=1 tools/aprovisionar.sh          # con alta en el IAM
#   APK=... SERIES="A B" tools/aprovisionar.sh    # solo esas unidades
#
# Resultado: una línea por unidad en aprovisionamiento-AAAAMMDD-HHMM.csv
# (serie, bwc, depurable, resultado, detalle) y un log por unidad en la misma carpeta.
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
PKG=com.falconone.bodycamserver
ADMIN="$PKG/.FalconDeviceAdmin"
MAIN="$PKG/.MainActivity"
ACCESIBILIDAD="$PKG/.ButtonAccessibilityService"
APK=${APK:-}
ALTA=${ALTA:-0}
# Dueña de la cuenta de contactos de fábrica (ver el paso 1).
CONTACTOS=com.android.contacts
PERMISOS="android.permission.CAMERA android.permission.RECORD_AUDIO android.permission.ACCESS_FINE_LOCATION android.permission.READ_PHONE_STATE android.permission.READ_EXTERNAL_STORAGE android.permission.WRITE_EXTERNAL_STORAGE"

DIR="aprovisionamiento-$(date +%Y%m%d-%H%M)"
CSV="$DIR.csv"

[ -n "$APK" ] && [ -f "$APK" ] || { echo "Falta el APK: APK=ruta/al.apk tools/aprovisionar.sh" >&2; exit 1; }

SERIES=${SERIES:-$("$ADB" devices | awk '$2 == "device" { print $1 }')}
[ -n "$SERIES" ] || { echo "No hay unidades por adb." >&2; exit 1; }

una() {
    local s=$1 log="$DIR/$1.log" bwc="" depurable="?"
    a() { "$ADB" -s "$s" "$@"; }
    fin() { echo "$s,$bwc,$depurable,$1,$2" >> "$CSV"; echo "[$s] $1 $2"; }
    {
        echo "== $s $(date)"
        # Cuentas: la W1 trae de fábrica la cuenta local de contactos de Unisoc
        # (sprd.com.android.account.*). Basta para que Android rechace el rol, así
        # que se esconde un momento su app (Contactos) y se devuelve tras el paso 5.
        # No se borra nada. Cualquier OTRA cuenta para la unidad.
        local otras
        otras=$(a shell dumpsys account | grep "Account {" | grep -vc "type=sprd.com.android.account")
        [ "$otras" = "0" ] || { fin FALLO "tiene $otras cuenta(s) que no son de fábrica"; return; }
        if a shell dumpsys device_policy | grep -qi "Device Owner"; then
            a shell dumpsys device_policy | grep -qi "$PKG" || { fin FALLO "ya tiene otro device owner"; return; }
        fi

        a install -r "$APK" || { fin FALLO "install"; return; }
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
            [ $r -eq 0 ] || { fin FALLO "set-device-owner"; return; }
        fi
        a shell dumpsys device_policy | grep -qi "$PKG" || { fin FALLO "rol no aplicado"; return; }

        if [ "$ALTA" = "1" ]; then
            bash "$(dirname "$0")/alta-bodycam-iam.sh" "$s" || { fin FALLO "alta IAM (rol puesto, adb abierto)"; return; }
        fi
        bwc=$(a shell run-as "$PKG" cat shared_prefs/aeria_bwc_identity.xml 2>/dev/null | grep -o 'BWC-[0-9A-F]*' | head -1)

        # Último paso: con release, al abrirse la app cierra adb.
        a shell am start -n "$MAIN" >/dev/null
        fin OK "$([ "$depurable" = no ] && echo 'adb cerrado por la app' || echo 'debug: adb abierto')"
    } >> "$log" 2>&1
    tail -1 "$log"
}

mkdir -p "$DIR"
echo "serie,bwc,depurable,resultado,detalle" > "$CSV"
echo "APK: $APK"
echo "Unidades: $(echo $SERIES | wc -w)"
for s in $SERIES; do una "$s" & done
wait
echo
echo "Resumen ($CSV):"
column -s, -t < "$CSV" 2>/dev/null || cat "$CSV"
echo
echo "OK: $(grep -c ',OK,' "$CSV")  FALLO: $(grep -c ',FALLO,' "$CSV")"
