# Prueba de entrega a producción: una bodycam, dos oficiales

Completa `aeria-contracts/prueba-de-turno.md`, que prueba **un** turno de **un** agente con la build
debug. Esta prueba responde a otra pregunta: **¿se puede entregar una W1 con el APK release para que
la usen varios oficiales, por turnos, sin mezclar a nombre de quién queda cada vídeo o cada SOS?**

- Creado: 2026-12-13, por la sesión BODYCAM. Develop en `289edc1` o posterior.
- Hace falta: una W1 **recién formateada**, dos oficiales de prueba (A y B), el teléfono de cada uno,
  el panel de Nexus abierto como supervisor y este PC.
- Apuntad cada paso: **OK**, **FALLA** (qué se vio) u **OMITIDO**.

> **El release cierra adb.** Tras aprovisionar, con el APK release y el rol de propietario, la
> depuración USB queda bloqueada. Todo lo de después se comprueba **en la pantalla de la W1 y en el
> panel**, nunca con adb. Para recuperar la unidad: una actualización desde Nexus, o borrarla desde
> el modo recuperación y aprovisionarla otra vez.

---

## 0. Decisiones y requisitos previos (sin ellos no se empieza)

| # | Qué | Quién |
|---|---|---|
| 0.1 | **Qué W1 se usa.** La de pruebas (BWC-7D6F) lleva el debug y no admite el release encima: habría que desinstalar y perder su identidad. Lo recomendado es una **segunda W1**. Si solo hay una, el usuario decide si se sacrifica BWC-7D6F (desinstalar y dar de alta de nuevo). | Usuario |
| 0.2 | **¿Se exige el login para usar la cámara?** (`SesionLogin.EXIGIDO`, hoy `false`). Con `false` se graba sin sesión y lo grabado sale `UNASSIGNED`. Se hace la prueba con el valor que vaya a producción. | Usuario |
| 0.3 | **Qué pasa con la sesión al entregar la cámara.** Hoy dura lo que diga Nexus (`expires_in`, como mucho 12 h). Si A no cierra sesión, lo que grabe B sin sesión propia **queda a nombre de A**. Hay que elegir: cerrar sesión a mano (procedimiento), caducidad corta, cerrarla al poner la cámara a cargar, o varias de estas. | Usuario + Nexus |
| 0.3b | En el servidor (ya hecho): un login nuevo en la misma unidad cierra el anterior, y el logout caduca el `WLOGIN-`. Nexus propone **b + c**: cerrar la sesión al ponerla a cargar o en el dock y tras N min sin actividad, y mostrar siempre el oficial en la pantalla de grabar. Opcionalmente **a**: caducidad propia del largo de un turno. | Usuario |
| 0.3c | **Keystore de release** (app-updates.md §6): decidir que es el `falconone-release.jks` y hacer copia de seguridad. La migración **0046** (§4.6) tiene que estar desplegada en producción. | Usuario + Nexus |
| 0.4 | Dos oficiales de prueba en producción: alta en **Users** con placa, «Set bodycam PIN» y QR de alta de cada teléfono. Crear cuentas en producción necesita tu OK. | Usuario (o Nexus con su OK) |
| 0.5 | El APK release está compilado y firmado (`app-release.apk`, CN=FalconOne, SHA-256 `ddc59fd4…`). Apuntar el commit. | BODYCAM |
| 0.6 | El `upload.conf` / la configuración del release apunta a **producción**, con las subidas activas. | BODYCAM |
| 0.7 | El panel no tiene evidencia ni SOS de la W1 nueva (punto de partida limpio). | Nexus |

## 1. Aprovisionar la unidad (lo que hará el proveedor o el almacén)

| # | Qué | Debe verse |
|---|---|---|
| 1.1 | En la W1 formateada: activar a mano las Opciones de desarrollador y la depuración USB. Conectarla. | `adb devices` la lista. |
| 1.2 | `APK=app-release.apk ALTA=1 tools/aprovisionar.sh` | CSV con `resultado=OK`, `depurable=no` y el BWC nuevo. Medir cuánto tarda por unidad. |
| 1.3 | Mirar la pantalla de la W1. | Arranca sola nuestra app, en vertical, y la barra del sistema no sale girada. |
| 1.4 | `adb devices` | La W1 ya **no** aparece (adb cerrado por el release). |
| 1.5 | Panel → **Devices**. | La unidad nueva aparece dada de alta, con su BWC. |
| 1.6 | Probar a salir de la app: botones de inicio, atrás y recientes, desplegar la barra, mantener el botón de encendido. | No se sale de la app ni se despliega la barra. Apagar y reiniciar sí. |
| 1.7 | Ajustes → restablecer (si se llega). Reiniciar en modo seguro. | Bloqueados. |
| 1.8 | Desactivar la hora automática. | No se deja. |

## 2. Turno del oficial A, con teléfono

| # | Qué | Debe verse |
|---|---|---|
| 2.1 | A abre su teléfono (PIN) y conecta la W1. | El carrusel muestra el nombre de A. Panel: A en el Live Map con la bodycam. |
| 2.2 | Grabar 1 min con el botón **físico** F4. Parar y contestar **Sí**. | REC y después UPLOAD x%. No se encienden el IR ni la linterna. |
| 2.3 | Grabar 30 s con el botón **en pantalla** (carrusel, página Record). Parar y contestar **Sí**. | Igual que 2.2. |
| 2.4 | SOS desde la W1: mantener 2 s en la página SOS del carrusel. Cancelarlo desde el teléfono. | Panel: un solo SOS, **a nombre de A**, con posición. |
| 2.5 | Grabar 30 s y **apagar el teléfono de A antes de que suba**. | La grabación queda pendiente en la W1. |
| 2.6 | Fin del turno: A suelta la cámara desde su teléfono (UNBIND) y cierra la sesión. | El carrusel ya no muestra a A. |

## 3. Entrega a B, con teléfono

| # | Qué | Debe verse |
|---|---|---|
| 3.1 | B conecta su teléfono a la misma W1. | El carrusel muestra el nombre de B. |
| 3.2 | La grabación pendiente de 2.5 se sube con la sesión de B. | Panel: el incidente queda **a nombre de A** (oficial, placa y `binding_id` de A), no de B. |
| 3.3 | B graba 1 min y contesta **Sí**. | Panel: a nombre de **B**. |
| 3.4 | B lanza un SOS desde la W1 y lo cancela. | Panel: SOS **a nombre de B**. |
| 3.5 | B cierra el turno (UNBIND). | — |

## 4. Login en la propia cámara, sin teléfono (§4.6)

| # | Qué | Debe verse |
|---|---|---|
| 4.1 | A entra en la W1 con placa y PIN (página **Sign in** del carrusel). | Entra; el carrusel muestra a A. |
| 4.2 | A graba 30 s y contesta **Sí**, sin teléfono. | Sube con la red de la W1 (wifi). Panel: a nombre de A, con `binding_id` `WLOGIN-…`. |
| 4.3 | A lanza un SOS sin teléfono. | **Apuntar qué pasa.** Nexus ya acepta el SOS directo de la W1 (`POST /api/sos/start`, `heartbeat` y `stop` con el token de §4.6, `source=bodycam`), pero la W1 **todavía no lo llama**: hoy no llegará al panel. Nexus lo considera bloqueante para un turno sin teléfono. |
| 4.4 | **A NO cierra sesión.** B coge la cámara y graba 30 s sin entrar. | **Caso de riesgo:** apuntar a nombre de quién queda. Con el código de hoy saldrá **a nombre de A**. Comprobar que el procedimiento elegido en 0.3 lo evita. |
| 4.5 | B conecta su teléfono con la sesión de A abierta. | La sesión de A se cierra sola (logout en Nexus) y la cámara pasa a B. |
| 4.6 | B suelta la cámara. A entra otra vez en la W1 y pulsa **Sign out**. | Sale; el carrusel no muestra a nadie. |
| 4.7 | Con `EXIGIDO` como vaya a producción, grabar sin nadie conectado. | `false`: graba como `UNASSIGNED` y el panel lo muestra así. `true`: comprobar qué deja hacer la W1. |
| 4.8 | Reiniciar la W1 con una sesión abierta. | La sesión se pierde al reiniciar (se guarda solo en memoria). |

## 5. Wifi, Bluetooth y actualización

| # | Qué | Debe verse |
|---|---|---|
| 5.1 | Desde el carrusel: apagar y encender el Bluetooth y el wifi; pasar a la siguiente red. | Funciona sin la barra del sistema. Si el wifi del sitio no está guardado, apuntarlo: hoy no se pueden añadir redes desde la app. |
| 5.2 | Panel → **App updates**: subir el APK con app=bodycam y un versionCode mayor, firmado con la MISMA clave, y pulsar Publish. | La W1 se actualiza **sola, sin preguntar**, vuelve a abrir la app y conserva la identidad y los vídeos pendientes. Devices: `app_update` `offered`/`silent` y después la versión nueva. |

## 6. Cierre

| # | Qué | Debe verse |
|---|---|---|
| 6.1 | Panel → **Incidents**: revisar todos los de la prueba. | Cada uno a nombre de quien grabó; ninguno cruzado entre A y B (salvo lo apuntado en 4.4). |
| 6.2 | Panel → **SOS**. | Cada SOS a nombre de quien lo lanzó. |
| 6.3 | Panel → Devices → health de la W1. | `held_uploads = 0`. |
| 6.4 | Cadena de custodia de un incidente de A subido por B (3.2). | Muestra quién grabó y por qué sesión se subió. |

---

## Qué se considera aprobado

- Ningún vídeo ni SOS queda a nombre de un oficial que no lo grabó (salvo 4.4, que se cubre con lo
  decidido en 0.3).
- El aprovisionamiento funciona sin tocar nada a mano, salvo activar la depuración USB.
- El oficial no puede salir de la app ni borrar la unidad.
- La actualización silenciosa funciona: con adb cerrado, es la **única** forma de arreglar una
  unidad entregada sin borrarla.

## Resultados

| Fecha | Quién | Build (commit) | W1 (BWC) | OK / FALLA / OMITIDO | Notas |
|---|---|---|---|---|---|
| | | | | | |
