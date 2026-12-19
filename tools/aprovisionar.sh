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
#   2. instalar el APK (adb install -r: sobre la app existente, sin borrar datos). Si ya
#      está ese mismo APK (sha256) no se reinstala, y si la unidad lleva una versión más
#      nueva se deja: así se puede relanzar sobre una W1 ya aprovisionada a la que solo
#      le falta el alta (16-dic);
#   3. activar el servicio de accesibilidad (teclas físicas con la pantalla apagada);
#   4. conceder los permisos (la app también lo hace sola al ser propietaria);
#   5. dpm set-device-owner;
#   6. escribir /sdcard/FalconOne/upload.conf con las direcciones de Nexus (BASE_URL y
#      API_URL). Sin él la unidad no sube, no entra con placa y PIN, no avisa del SOS y
#      no se actualiza. Sin token: en release solo valen el del teléfono y el de la
#      sesión propia;
#   6b. opcional, WIFI_CONF=fichero: copiarlo a /sdcard/FalconOne/wifi.conf (una red
#      por línea, formato del QR de Android: WIFI:T:WPA;S:nombre;P:clave;;). La app
#      guarda las redes, se conecta a la primera y BORRA el fichero;
#   6c. ALTA (por defecto, 1): alta de identidad contra el IAM de Nexus (16-dic):
#      la unidad deja su CSR en /sdcard/FalconOne/alta/, se manda a
#      POST {API_URL}iam/devices/enroll con el token de alta, y el certificado y las
#      anclas vuelven a la unidad, que comprueba la posesión de la clave. Vale con
#      release: la app atiende el alta solo si aún no tiene identidad y adb está
#      encendido, y una release SIN alta deja adb abierto. Con el alta hecha, la app
#      CIERRA ADB a los pocos segundos. Una unidad que ya tenía alta se respeta.
#      Token: IAM_ENROLLMENT_TOKEN, o el fichero TOKEN_ALTA (/etc/aeria/alta.token).
#      Hacen falta openssl, curl, base64 y python3;
#   7. abrir la app (si el alta no lo hizo ya): aplica las políticas. Con un APK
#      release y la unidad dada de alta, ESTO CIERRA ADB. Con debug, adb sigue abierto.
#
# Antes de tocar ninguna unidad se comprueba la FIRMA del APK: tiene que ser la de
# falconone-release.jks (FIRMA). Hace falta apksigner (Debian: `apt install apksigner`;
# Windows: build-tools del SDK, APKSIGNER=.../apksigner.bat). Con un APK debug, FIRMA=no.
#
# Uso:
#   tools/aprovisionar.sh RUTA.apk [SERIE ...]
#   APK=RUTA.apk [SERIES="A B"] [ALTA=0] [WIFI_CONF=redes.conf] [FIRMA=no] [MODELOS="X Y"] [REGISTRO=dir] tools/aprovisionar.sh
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
#   14 falló el alta (CSR, certificado o respuesta de Nexus inesperada)
#   15 no se pudo escribir upload.conf o wifi.conf
#   16 la app no arrancó
#   17 sin token de alta, o Nexus lo rechazó (401/403)
#   18 Nexus ya tiene esa BWC dada de alta (unidad restablecida): pulsar «Allow
#      re-enrollment» en Devices del panel y volver a conectarla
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
ALTA=${ALTA:-1}
WIFI_CONF=${WIFI_CONF:-}
TOKEN_ALTA=${TOKEN_ALTA:-/etc/aeria/alta.token}
PY=${PYTHON:-$(command -v python3 || command -v python)}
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

if [ "$ALTA" = "1" ]; then
    # El token no se escribe nunca en el log ni en el CSV.
    TOKEN=${IAM_ENROLLMENT_TOKEN:-$(cat "$TOKEN_ALTA" 2>/dev/null | tr -d '\r\n')}
    for h in openssl curl base64; do
        command -v "$h" >/dev/null 2>&1 || { echo "Falta $h para el alta (o ALTA=0)." >&2; exit 2; }
    done
    [ -n "$PY" ] || { echo "Falta python3 para el alta (o ALTA=0)." >&2; exit 2; }
fi
[ -z "$WIFI_CONF" ] || [ -f "$WIFI_CONF" ] || { echo "WIFI_CONF no existe: $WIFI_CONF" >&2; exit 2; }

[ -n "$SERIES" ] || SERIES=$("$ADB" devices | awk '$2 == "device" { print $1 }')
[ -n "$SERIES" ] || { echo "No hay unidades por adb." >&2; exit 3; }

una() {
    local s=$1 log="$DIR/$1.log" bwc="" depurable="?"
    a() { "$ADB" -s "$s" "$@"; }
    fin() { echo "$s,$bwc,$depurable,$1,$2,$3" >> "$CSV"; echo "$2" > "$DIR/$s.rc"; echo "[$s] $1 ($2) $3"; }
    {
        echo "== $s $(date)"
        [ "$(a get-state 2>/dev/null | tr -d '\r')" = device ] || { fin FALLO 3 "la unidad no responde por adb (¿llave de la Pi sin aceptar?)"; return; }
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

        # Reinstalar el MISMO APK mataría la app (y una grabación en curso): si el
        # instalado es idéntico (sha256 del base.apk), no se toca. Si la unidad ya
        # lleva una versión más nueva (se actualizó por el dock), se sigue sin
        # instalar: el alta y lo demás valen igual.
        local apk_unidad sha_unidad sha_local salida
        apk_unidad=$(a shell pm path "$PKG" 2>/dev/null | tr -d '\r' | sed -n 's/^package://p' | head -1)
        sha_unidad=$([ -n "$apk_unidad" ] && a shell sha256sum "$apk_unidad" 2>/dev/null | tr -d '\r' | cut -d' ' -f1)
        sha_local=$(sha256sum "$APK" | cut -d' ' -f1)
        if [ -n "$sha_unidad" ] && [ "$sha_unidad" = "$sha_local" ]; then
            echo "app ya instalada con este mismo APK: no se reinstala"
        else
            salida=$(a install -r "$APK" 2>&1); echo "$salida"
            if ! echo "$salida" | grep -q "^Success"; then
                if [ -n "$apk_unidad" ] && echo "$salida" | grep -q "INSTALL_FAILED_VERSION_DOWNGRADE"; then
                    echo "la unidad ya lleva una versión más nueva: se deja"
                else
                    fin FALLO 12 "install"; return
                fi
            fi
        fi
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

        a shell "mkdir -p /sdcard/FalconOne && printf 'base_url=%s\napi_url=%s\n' '$BASE_URL' '$API_URL' > /sdcard/FalconOne/upload.conf"
        a shell cat /sdcard/FalconOne/upload.conf | tr -d '\r' | grep -qx "api_url=$API_URL" \
            || { fin FALLO 15 "upload.conf no escrito (rol puesto, adb abierto)"; return; }

        if [ -n "$WIFI_CONF" ]; then
            # Lleva claves: la app lo importa al arrancar y lo borra.
            a push "$WIFI_CONF" /sdcard/FalconOne/wifi.conf >/dev/null \
                || { fin FALLO 15 "wifi.conf no copiado (rol puesto, adb abierto)"; return; }
        fi

        local abierta=no detalle_alta=""
        if [ "$ALTA" = "1" ]; then
            alta || return
            abierta=si
        fi
        if [ -z "$bwc" ]; then
            # run-as solo existe en debug; con release el BWC lo da el alta o la pantalla.
            bwc=$(a shell run-as "$PKG" cat shared_prefs/aeria_bwc_identity.xml 2>/dev/null | grep -o 'BWC-[0-9A-F]*' | head -1)
            [ -n "$bwc" ] || bwc="(sin alta)"
        fi

        # Último paso: con release y alta, al abrirse la app cierra adb (puede cortar
        # esta misma orden: solo cuenta como fallo un error explícito de am). Si el alta
        # ya abrió la app, no se repite: adb se está cerrando.
        if [ "$abierta" = no ]; then
            local arranque
            arranque=$(a shell am start -n "$MAIN" 2>&1 | tr -d '\r')
            echo "$arranque"
            if echo "$arranque" | grep -q "^Error"; then fin FALLO 16 "la app no arrancó"; return; fi
        fi
        if [ "$depurable" = si ]; then
            fin OK 0 "debug: adb abierto${detalle_alta:+; $detalle_alta}"
        elif [ "$ALTA" = "1" ]; then
            fin OK 0 "$detalle_alta; adb cerrado por la app"
        else
            fin OK 0 "SIN ALTA (ALTA=0): adb sigue abierto hasta que se dé de alta"
        fi
    } >> "$log" 2>&1
    tail -1 "$log"
}

# Alta de identidad (paso 6c). Usa las variables de una(): s, bwc, a, fin, detalle_alta.
# Devuelve 0 si la unidad queda dada de alta (o ya lo estaba); si no, llama a fin.
alta() {
    local d="$DIR/$s-alta" r i
    mkdir -p "$d"
    [ -n "${TOKEN:-}" ] || { fin FALLO 17 "sin token de alta (IAM_ENROLLMENT_TOKEN o $TOKEN_ALTA); rol puesto, adb abierto"; return 1; }

    # 1. CSR. Se fuerza el cierre para que la orden entre por onCreate.
    a shell rm -rf /sdcard/FalconOne/alta
    a shell am force-stop "$PKG"
    a shell am start -n "$MAIN" --es bwc_enroll 1 >/dev/null
    for i in $(seq 30); do
        if [ "$(a get-state 2>/dev/null | tr -d '\r')" != device ]; then
            # Solo una unidad YA dada de alta cierra adb al abrirse: se respeta.
            bwc="(ya dada de alta)"; detalle_alta="ya tenía alta"; return 0
        fi
        r=$(a shell cat /sdcard/FalconOne/alta/resultado.txt 2>/dev/null | tr -d '\r')
        case "$r" in
            YA_DE_ALTA*) bwc=${r#YA_DE_ALTA }; detalle_alta="ya tenía alta"; return 0 ;;
            FALLO*) fin FALLO 14 "alta: $r (rol puesto, adb abierto)"; return 1 ;;
        esac
        a shell test -s /sdcard/FalconOne/alta/bwc.csr.pem && break
        sleep 1
    done
    a pull /sdcard/FalconOne/alta/bwc.csr.pem "$d/bwc.csr.pem" >/dev/null 2>&1 \
        || { fin FALLO 14 "la unidad no generó el CSR (rol puesto, adb abierto)"; return 1; }
    openssl req -in "$d/bwc.csr.pem" -verify -noout 2>/dev/null \
        || { fin FALLO 14 "CSR ilegible o con firma mala"; return 1; }
    bwc=$(openssl req -in "$d/bwc.csr.pem" -noout -subject -nameopt multiline | sed -n 's/^ *commonName *= *//p')

    # 2. Alta en Nexus.
    local modelo so version codigo
    modelo=$(a shell getprop ro.product.model | tr -d '\r')
    so=$(a shell getprop ro.build.version.release | tr -d '\r')
    version=$(a shell dumpsys package "$PKG" | tr -d '\r' | sed -n 's/^ *versionName=//p' | head -1)
    "$PY" - "$d/bwc.csr.pem" "$modelo" "$so" "$version" > "$d/peticion.json" <<'PY'
import json, sys
csr, modelo, so, version = sys.argv[1:5]
print(json.dumps({
    "csr_pem": open(csr, encoding="ascii").read(),
    "device_kind": "bodycam",
    "attributes": {"model": modelo, "os_version": so, "app_version": version},
}))
PY
    codigo=$(curl -s -m 30 -o "$d/respuesta.json" -w '%{http_code}' \
        -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" \
        --data-binary @"$d/peticion.json" "${API_URL}iam/devices/enroll")
    case "$codigo" in
        201) ;;
        409) fin FALLO 18 "Nexus ya tiene $bwc: «Allow re-enrollment» en Devices y volver a conectarla (adb abierto)"; return 1 ;;
        401|403) fin FALLO 17 "Nexus rechazó el token de alta ($codigo)"; return 1 ;;
        *) fin FALLO 14 "Nexus respondió $codigo al alta de $bwc: $(head -c 200 "$d/respuesta.json")"; return 1 ;;
    esac
    # La respuesta se guarda ANTES de instalar: Nexus no puede volver a emitir el
    # certificado (repetir da 409), y sin esto se perdería si la instalación falla.
    "$PY" - "$d" <<'PY' || { fin FALLO 14 "respuesta de Nexus ilegible"; return 1; }
import json, os, sys
d = sys.argv[1]
r = json.load(open(os.path.join(d, "respuesta.json"), encoding="utf-8"))
for nombre, clave in (("bwc.crt", "certificate_pem"), ("device-ca.pem", "device_ca_pem"), ("user-ca.pem", "user_ca_pem")):
    open(os.path.join(d, nombre), "w", newline="\n").write(r[clave])
open(os.path.join(d, "meta"), "w", newline="\n").write(f'{r["device_id"]} {r["not_after"]}\n')
PY
    local device_id not_after
    read -r device_id not_after < "$d/meta"
    [ "$device_id" = "$bwc" ] || { fin FALLO 14 "Nexus emitió para $device_id y la unidad es $bwc"; return 1; }
    openssl verify -CAfile "$d/device-ca.pem" "$d/bwc.crt" >/dev/null 2>&1 \
        || { fin FALLO 14 "el certificado no lo firma la CA de dispositivos que vino con él"; return 1; }

    # 3. Certificado y anclas a la unidad, que prueba la posesión de la clave.
    a shell rm -f /sdcard/FalconOne/alta/resultado.txt
    a shell am force-stop "$PKG"
    a shell am start -n "$MAIN" \
        --es bwc_cert "$(base64 -w0 "$d/bwc.crt")" \
        --es bwc_anchor "$(base64 -w0 "$d/device-ca.pem")" \
        --es bwc_user_anchor "$(base64 -w0 "$d/user-ca.pem")" >/dev/null
    for i in $(seq 20); do
        r=$(a shell cat /sdcard/FalconOne/alta/resultado.txt 2>/dev/null | tr -d '\r')
        case "$r" in
            OK*) detalle_alta="alta $bwc hasta $not_after"; return 0 ;;
            FALLO*) fin FALLO 14 "la unidad no instaló el certificado: $r (respuesta guardada en $d)"; return 1 ;;
        esac
        sleep 1
    done
    fin FALLO 14 "la unidad no confirmó el certificado (respuesta guardada en $d)"; return 1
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
