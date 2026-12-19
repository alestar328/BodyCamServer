# DEVLOG — BodyCamServer (unidad bodycam)

Bitácora de desarrollo de la app de la unidad. Se actualiza cada día de trabajo.
Regla: cada entrada nueva va ARRIBA, con fecha, qué se hizo, decisiones tomadas y
próximo paso. Es la gemela del `DEVLOG.md` de AeriaNexusPrototype, y sirve para lo
mismo: retomar el desarrollo en cualquier sesión.

Empieza el 2026-09-09. Lo anterior a esa fecha no está aquí: las horas y las entregas
están en `SEGUIMIENTO.md` y el detalle técnico, en los mensajes de commit.

---

## 2026-12-07 (4) — TOR 169 y 91: estado y cuenta atrás de la post-grabación en pantalla

- **91:** durante los 30 s de post-grabación, la pantalla de la W1 cambia «● REC hh:mm:ss» por «■ STOP IN 27s». Al pulsar parar se despierta la pantalla para que el agente vea que la parada se atendió; antes seguía viéndose REC y podía pensar que no había parado. 175 tests. SIN COMMITEAR (lo hace el usuario).
- **169:** nada nuevo que programar. `device_clock` va en el manifest desde `96232fe`, y Nexus lo usa en el rótulo (desplegado `ea60f95`).
- **Falta comprobarlo en la W1** (hoy no está conectada por adb): con la build de `dev_production_noAIyet` instalada, un incidente nuevo debe traer `device_clock` (skew_ms pequeño) y `recording` (pre_record_s ≥ 30, post_record_s ≈ 30). Durante la post-grabación, la cuenta atrás en pantalla.

## 2026-12-07 (3) — Decisiones del usuario: TOR 91, 125/151, 1 y 92. PROGRAMADO, SIN INSTALAR

Decisiones transmitidas por aeria-nexus-83. Rama `dev_production_noAIyet`. Tests: 172 en verde (9 nuevos en `DecisionesTor7DicTest`).

- **91, 30 s + 30 s.** `PRE_ROLL_MILLIS` = 30 s: el real queda entre 30 y 45 s por el redondeo a segmento.
  - Post-grabación: al pulsar parar (botón, BT o F4) se sigue grabando `POST_ROLL_MILLIS` = 30 s y después se sella. Una segunda parada durante ese rato se ignora.
  - Volver a grabar durante la post-grabación SIGUE el mismo incidente. Un apagado o desarme sella en el momento.
  - La pregunta «¿Enviar?» sale al sellar, es decir, 30 s después de pulsar. En pantalla se sigue viendo REC durante la post-grabación.
  - El manifest lleva `recording` {profile, width, height, pre_record_s, post_record_s}, con los segundos reales. `grabacion.json` en la carpeta privada guarda el perfil y la hora de la pulsación.
- **125/151, EVD-007 ENCENDIDO.** `DELETE_PLAINTEXT = true`.
  - Se borran los .mp4 (y el JPG de una foto) solo con un recibo `accepted`, con el hash propio y FIRMADO (`kid` rcpt-… y `signature`, `ChunkedUploader.reciboFirmado`). La firma no se verifica criptográficamente: el contrato lo deja opcional.
  - Nunca se borra un retenido ni el `.fev`. `EstadoIncidente` ya aceptaba un incidente sin .mp4 con su .fev entero.
  - Desde esta build, por MTP y en la unidad solo quedan los .fev de lo ya entregado.
- **1, perfil desde Nexus.** `REC_PROFILE:<1080p|720p>`, acordado con el móvil (aerianexusprototype-51) y escrito en `transport.md` §4.1.
  - Solo v2 y con el teléfono acreditado. Respuestas `REC_PROFILE_OK` / `REC_PROFILE_FAIL` (unknown_profile, not_encrypted, not_authenticated, storage).
  - Armada sin grabar, se rearma con el perfil nuevo (el anillo empieza de cero). Grabando, entra al acabar. `health.recording_profile` en el STATUS.
- **92, SOS con posición.** Tras `BTN_STREAM_START` (botón F3 de la W1), solo por v2 y con un fijo de menos de 10 min, sale `SOS_POS:{gps}`. Es el mismo JSON que el `gps` del STATUS (`transport.md` §4.2).
  - El SOS lanzado desde el panel táctil no manda BTN_STREAM_START (ya era así), así que tampoco SOS_POS: ahí el teléfono usa el último `gps` del STATUS.
- **STATUS en la post-grabación** (lo pidió el móvil, por el relé de las gafas): `recording: false` + `post_roll_s` con los segundos que faltan (`transport.md` §4.4). `capture_state` sigue en RECORDING. Commit aparte; 173 tests.
- **186/93, la W1 no suena el PTT de su propio teléfono.** `PHONE_UID:<uid sin signo>`, acordado con el móvil (`transport.md` §4.3). `LivestreamService.silenciarTelefonoPropio` hace muteRemoteAudioStream y lo repite al entrar o reentrar en el canal y cuando ese uid entra. Se olvida al caer el BT o con UNBIND_OK. 174 tests.
- **Para probar en la W1:**
  1. Grabar, parar y comprobar que se graban 30 s más.
  2. Volver a grabar durante esos 30 s: debe seguir el mismo INC.
  3. El manifest lleva `recording` con post_record_s ≈ 30.
  4. Tras el recibo, el .mp4 desaparece y queda el .fev.
  5. Desde Nexus, poner 720p: la unidad se rearma y el siguiente vídeo sale a 1280x720.
  6. SOS con el botón: en el teléfono, posición de la bodycam.
  7. PTT desde el teléfono del agente: la W1 no lo suena; el de otro agente, sí.

## 2026-12-07 (2) — TOR en PARTIAL: 5 (ruido) programada; guías de prueba de 21 y 23

Encargo de aeria-nexus-83, pedido por el usuario. Va en la rama `dev_production_noAIyet`. Esperan a que decida el usuario: 91 (60 s), 125/151 (EVD-007) y 1 (dónde se elige 720/1080).

**TOR 5, cancelación de ruido. PROGRAMADA, SIN INSTALAR.**
- `EfectosMicrofono.kt` cuelga del AudioRecord de `GrabadorEvidencia`, por su sesión, NoiseSuppressor, AcousticEchoCanceler y AutomaticGainControl, si el equipo los ofrece. Es el único micro, así que el directo y la evidencia oyen lo mismo. La fuente sigue siendo MIC, no VOICE_COMMUNICATION, para no cambiar el enrutado.
- Nunca lanza: si un efecto falla, se graba como antes. Interruptor `EfectosMicrofono.ACTIVAR`.
- El manifest lleva `audio_processing` {source: mic, noise_suppression, echo_cancellation, auto_gain}, cada uno on / off / unavailable. Falta en manifest-schema: se pide a Nexus.
- **Ojo:** el 2-dic, audio_flinger de la W1 mostraba `preprocessors:0`. Puede que la W1 no ofrezca ninguno: entonces el manifest dirá `unavailable` y la TOR 5 no se cumple solo con software. Se sabe al instalar, con `logcat -s FalconMic` («efectos del micro: …»).
- Tests: 163 en verde (3 nuevos en `EfectosMicrofonoTest`).

**TOR 21, cómo se demuestra (prueba de turno).** La pantalla de 3 cm se ve girada.
1. En reposo (anillo armado): «BAT nn%» en pantalla. Comparar con `adb shell dumpsys battery` (level).
2. Grabando: el indicador REC y, debajo, «BAT nn%», sin tapar avisos. El LED también indica la carga (80/40).
3. Al parar: «SAVING» unos segundos, luego «UPLOAD x%» y, al terminar, «UPLOADED» durante 60 s.
4. Batería baja: `adb shell dumpsys battery unplug` y `adb shell dumpsys battery set level 20`. Debe salir «LOW BATT 20%» y el móvil, `waiting_charge`. Después, `adb shell dumpsys battery reset`.
5. Prueba visual: una foto de la pantalla en cada estado (reposo, REC, SAVING/UPLOAD, LOW BATT).

**TOR 23, descarga por USB: pasos de la prueba de punta a punta.**
- **Bloqueo previo:** este PC tiene Smart App Control ACTIVO (valor 1, comprobado el 7-dic) y no deja ejecutar `AeriaDescarga.exe` sin firmar. NO apagarlo sin pensarlo: en Windows 11, una vez apagado no se puede volver a encender sin reinstalar. Opciones: (a) otro PC con Windows sin Smart App Control; (b) firmar el .exe con un certificado de firma de código, que hará falta igualmente para las comisarías.
- El .exe está al día con el código (29-nov, índice de formato 2). No usar uno anterior.
1. En la W1, con la build instalada, grabar 1 o 2 incidentes cortos y esperar a que se cierren.
2. Conectar la W1 por USB al PC y, en la W1, elegir «Transferencia de archivos» (MTP). Comprobar en «Este equipo» que aparece y que se ve `FalconOne/`.
3. Comprobar que la W1 publicó el índice: `adb shell cat /sdcard/FalconOne/descarga_pc.json` debe tener «formato»: 2 y los .fev de los incidentes cerrados.
4. Abrir `tools/descarga-pc/AeriaDescarga.exe`. Sale en la bandeja; la primera vez pregunta el disco de destino: elegir un USB externo.
5. Esperar a la copia. En `<disco>\Evidencias Bodycam\BWC-7D6F\incidents\…` deben estar SOLO los .fev (ni .mp4 en claro ni proxies), y en `registro_descargas.csv` una línea por fichero con su hash verificado.
6. Comprobar que en la W1 no se ha borrado nada.
7. Desenchufar y volver a enchufar: no debe copiar otra vez lo que ya está. Con un incidente nuevo, solo el nuevo.
8. Desenchufar el disco externo y enchufar la W1: debe volver a preguntar el destino.
Sin probar todavía: si la W1 sale por MTP, si se ven los .fev y si llega USB_STATE para publicar el índice.

## 2026-12-07 — Producción sin IA: la W1 deja de transcribir (rama `dev_production_noAIyet`)

Encargo de aeria-nexus-83, pedido por el usuario: producción sale sin IA y Nexus ya no usa la transcripción.
- Rama nueva `dev_production_noAIyet`, creada desde `96232fe` (dev_cifrado, la build recomendada para la prueba de turno). No se han tocado dev_cifrado ni main.
- Interruptor `BuildConfig.TRANSCRIPCION_EN_LA_UNIDAD`, **false por defecto**. Para encenderlo: `TRANSCRIPCION_EN_LA_UNIDAD=true` en local.properties. No se ha borrado código.
- Apagado: `Transcriber.enqueue` y `resumePending` no hacen nada y `necesitaElVideo` da false (una marca vieja no retiene el claro). `UploadService.startTranscript` y `uploadTranscript` no suben nada, tampoco una transcripción anterior ni un aviso ya en cola.
- Igual que antes: grabar, cerrar, subir el vídeo, directo, SOS, GPS, STATUS y salud. En el STATUS, el campo `transcript` dice `none`. A `TRANSCRIPT:<id>` el teléfono recibe `TRANSCRIPT_ERROR:<id>:none`. El contrato de subida no cambia.
- El modelo y whisper.cpp siguen dentro del APK (74 MB). Sacarlos lo aligeraría unos 31 MB, pero tocaría la compilación nativa; se deja para otro paso si se quiere.
- Tests: 160 en verde (2 nuevos en SubidaTest, con la transcripción apagada). APK de debug compilado, SIN INSTALAR.

## 2026-12-03 — TOR 169 (desviación del reloj en el manifest), TOR 91 (post-grabación) y lista de prueba de la W1

**Limpieza de la evidencia de prueba en la W1** (encargo de Nexus, con el OK del usuario). HECHA a las 17:13, hora de la W1.
- Borrados 9 incidentes (INC_000051 a 059, 1,8 GB): sdcard (claro, .fev, proxy, transcripción, manifest.fev) y `files/incidents`. Borrados también los índices de descarga al PC.
- Antes de borrar: 052 y 054-059 estaban subidos a producción con recibo; 051 y 053, `no_subir`. Ninguno cancelado, cola vacía.
- Intactos: identity/, ciclo/evidence-key.json, shared_prefs, upload.conf y `.incident_seq` (=59, para no repetir ids en producción). El búfer se recicla solo.
- Pendiente fuera de aquí: Nexus purga producción.

**Qué instalar para la prueba de turno (5.4)** (pregunta de Nexus, respondida). Rama `dev_cifrado`: 3f71618 ya lleva 5.1, 5.2, 172 y 110. La 169 está sin commitear: commitearla e instalar ese commit, encima y sin borrar datos.
- Comprobado en la APK de la W1: ya lleva el equivalente a 3f71618 (instalada el 2-dic a las 22:17 CET). Solo le falta `RelojUnidad`.
- La ubicación está concedida y la W1 no es device owner. Las subidas van ACTIVAS a producción. La lista de comprobación del turno se envió a Nexus para `prueba-de-turno.md`.

**169, reloj.** PROGRAMADO, SIN INSTALAR. 158 tests en verde (5 nuevos en `RelojUnidadTest`).
- La W1 no cambia su reloj. Lo pone en hora la hora automática del sistema (NTP, `auto_time=1`), y el 2-dic iba bien al segundo.
- `RelojUnidad.kt` mide la desviación con la cabecera `Date` de Nexus, en la comprobación de conexión que ya se hace cada 30 s, así que no añade ninguna petición. Se mide después del saludo TLS. Incertidumbre: ±(500 ms + medio viaje). Pasados 60 s de desviación avisa en el log.
- El manifest lleva un bloque nuevo, `device_clock` {source: server_date, skew_ms, uncertainty_ms, measured_age_s, auto_time}. Las horas grabadas no se corrigen nunca: lo corrige quien las muestra.
- Sin red se conserva la última medida con su edad. Si nunca hubo medida, el bloque no va.
- Con DeviceOwner, `fijarZona` deja además la hora automática encendida.
- No exige cambios del móvil. Propuesta para manifest-schema enviada a aeria-nexus.

**91, post-grabación:** no existe. Al parar se cierra el grabador y se sella el último segmento en el momento: 0 s después de la pulsación. La pre-grabación sigue en 20 s (lo decide el usuario).

**Lista de prueba de la W1** (lista de salida, 5.1 y 5.2). Instalar desde el commit; debug, sin «Clear app storage» y Cancelar si ofrece desinstalar.
1. Permiso de ubicación: concederlo al abrir la app.
2. Pantalla: «BAT nn%» bajo el REC.
3. 1080: grabar unos 30 s. El vídeo debe ser 1920x1080, no 1088.
4. 720: elegirlo (por ahora, broadcast de debug) y grabar 30 s: 1280x720.
5. Cierre: grabar 3-5 min y parar. «SAVING» debe durar segundos; luego «UPLOAD x%» y, en el móvil, «PREPARING ON CAMERA» y el % en UPLOADS.
6. GPS: con el móvil conectado y en exterior, el STATUS debe llevar `gps` (puede tardar en coger posición). Grabar fuera 1-2 min y comprobar que el manifest lleva `location`.
7. Salud: con el canal v2, el STATUS debe llevar `health` (charging, storage, pending/held, upload).
8. Batería: `adb shell dumpsys battery unplug` y `set level 20`. Debe salir «LOW BATT x%» y `waiting_charge` en el móvil. Después, `dumpsys battery reset`.
9. Reloj: tras 1 min con Wi-Fi, un incidente nuevo debe llevar `device_clock` en el manifest, con un skew_ms pequeño.
10. Nombres: el vídeo debe llevar en el nombre la hora de Filipinas aunque la W1 esté en otra zona.

## 2026-12-02 (10) — TOR 110: `health` en el STATUS. PROGRAMADO, SIN INSTALAR

- El usuario aprobó en esta sesión el contrato acordado por las tres sesiones (presence.md, «Bodycam health»).
- `SaludUnidad.kt` arma el objeto: charging, storage_free_mb/total_mb, pending_uploads, held_uploads + held{close_failed, declined, cancelled}, y upload{state, incident_id, progress, reason} con los estados de §5.4, o idle.
- Va en el STATUS solo con el canal v2. Lo que no se conoce se omite. La cola se recuenta cada 30 s como mucho.
- `CierreIncidente.intentosAgotados`: un incidente ENSAMBLADO cuyos intentos de cierre se agotaron cuenta como close_failed.
- Tests: 153 en verde (4 nuevos en `SaludUnidadTest`). Nexus y el móvil programan su parte con este OK.

## 2026-12-02 (9) — TOR 169: la hora de los nombres de evidencia ya no depende de la zona del sistema. PROGRAMADO, SIN INSTALAR

- Medido en la W1 (solo lectura): el reloj UTC es correcto (como el del PC, al segundo). `auto_time=1` y `auto_time_zone=1`. La zona cambió sola el 2-dic de +08 a **Asia/Dubai (+04)**. El «desfase de 6 h» siempre fue la zona.
- **Fallo encontrado:** los nombres `<placa>_<yyyyMMdd>_<HHmmss>` se escribían en la zona del sistema, y `startMillisOf` los leía en la zona del momento. Si la zona cambiaba entre grabar y cerrar (o al reanudar), `start_epoch_ms` del manifest y `recorded_at` de la transcripción salían desplazados.
- Arreglo: `EvidenceStore.ZONA_EVIDENCIA = Asia/Manila` (+08, sin horario de verano) y `selloDeNombre()` para escribir y leer. También en las fotos. Los nombres anteriores (escritos a +08) se leen igual.
- `DeviceOwner.fijarZona` (solo con kiosco): zona automática apagada y Asia/Manila. La hora automática (NTP) sigue encendida.
- Corregida la documentación de `ajustarHora`, que partía de una premisa equivocada. No se usa.
- Nexus ya mide el desfase del reloj en cada subida (`receipt.device_clock.skew_ms`).
- Tests: 149 en verde (3 nuevos en `HoraEvidenciaTest`).
- TOR 110 («Bodycam health» v2 en presence.md): confirmado con aeria-nexus, solo por v2. Falta proponérselo al usuario.

## 2026-12-02 (8) — TOR 172: posición GPS en el manifest de cada grabación. PROGRAMADO, SIN INSTALAR

- Orden de trabajo aprobado por el usuario: 1) probar `cd8ee58`; 2) 172; 3) 169 (hora); 4) 152 (fps); 5) 110; 6) checklist, empezando por el kiosco. También puedo crear ramas propias y hacer commits en ellas.
- `RecorridoIncidente.kt`: guarda los fixes GNSS durante la grabación, uno cada 30 s como mucho, más el último al parar; máximo 480. Se guarda en `files/incidents/<id>/recorrido.json`. Vale una posición previa de hasta 10 min.
- `PosicionGnss`: ahora lleva la cuenta de quién lo usa (`telefono`, `grabacion`). Mientras se graba va encendido aunque no haya teléfono.
- Manifest: bloque opcional `location` {source: gnss, points: [{lat, lon, acc_m?, offset_ms}]}, con la línea de tiempo de los segmentos y el reloj monótono.
- Propuesta enviada a aeria-nexus-0b para manifest-schema.md.
- Tests: 146 en verde (6 nuevos en `RecorridoIncidenteTest`). Sin probar en la W1. Necesita el permiso de ubicación concedido.

## 2026-12-02 (7) — Estado de la W1 para producción, enviado a aeria-nexus-0b

- Lo pidió el usuario en la ventana de aeria-nexus. Respondido con las memorias y lo visto hoy, sin adb.
- Veredicto: lista para un piloto vigilado, no para producción.
- Bloquean: el PIN de la W1 (sin aprobar; hoy `EXIGIR_CANAL_CIFRADO=false` y el 8080 sin token), la clave real de Nexus, `DELETE_PLAINTEXT`, el kiosco sin probar y el keystore sin copia de seguridad.
- Además: el release firmado nunca se ha ejecutado, y hay mucho trabajo sin commitear.

## 2026-12-02 (6) — Cierre sin proxy, estados closing/waiting_charge y batería. PROGRAMADO, SIN INSTALAR

Aprobado por el usuario en esta sesión (A y B). El rótulo lo dibuja el panel de Nexus (opción a).

- `IncidentProxy.EN_LA_UNIDAD = false`: el cierre ya no hace el proxy (ni al parar ni al reanudar). Queda unir + cifrar + manifest. Los proxys pendientes de builds anteriores se siguen subiendo.
- `ProgresoSubida`: estados `closing` (0 %, «SAVING» en pantalla) y `waiting_charge` («LOW BATT x%»), y motivo `close_failed`. `cambiarSinPisar`: el cierre de un incidente no quita la pantalla a otra subida en curso.
- Se avisa `closing` al parar y al reanudar un cierre. Se avisa `failed:close_failed` en todos los `cierreFallido` y cuando se agotan los intentos.
- `Bateria.kt`: aplaza por debajo del 25 % sin cargar y sigue desde el 30 % o al enchufar. Lo alimenta el receptor de batería de `BtServerService`. Con batería escasa, la subida se para entre bloques (`waiting_charge:low_battery`) y Whisper espera antes de transcribir.
- Contrato: §5.4 de upload-protocol, en aeria-contracts y en `docs/`. Entrada nueva en el CHANGELOG de aeria-contracts.
- Tests: 140 en verde (8 nuevos en `CierreSinProxyTest`). Sin probar en la W1.

## 2026-12-02 (5) — Encargo: rediseñar el cierre de los incidentes. PLAN, sin programar

- Lo pide la sesión del móvil. El usuario aprobó allí el rumbo.
- INC_000058 se cerró a las 22:33:09 (hora de la W1) y empezó a subir. Proxy entregado con recibo accepted; el original sube con UPLOAD_PROGRESS v2 y el móvil lo muestra.
- Valoración: cifrar cuesta unos 5 s; el proxy, unos 15 min con un vídeo de 10 min. El claro se queda por EVD-007 (`DELETE_PLAINTEXT=false`), no porque el cierre sea lento.
- Plan propuesto: A) sacar el proxy del cierre; B) batería; C1) DELETE_PLAINTEXT, que decide el manager; C2) cifrar al grabar, caro. Consulta enviada a aeria-nexus-0b.

## 2026-12-02 (4) — «No sale el % ni el incidente en el móvil»: INC_000058 aún no está cerrado

- La W1 tiene la build de Android Studio instalada a las 20:22 (hora de la W1).
- INC_000058 es una grabación de 10 min (20:34-20:44): 447 MB. A las 20:52 seguía **sin `manifest.json.fev`**, porque `CierreIncidente.completar` estaba haciendo el proxy: 63 MB de unos 115 MB, a unos 8 MB/min.
- El orden de cierre es cifrado → proxy → manifest → `UploadService.startIncident`. Hasta que se escribe el manifest no hay subida, ni %, ni incidente que listar.
- `upload.conf` está activo (nexus.aeriaone.com) y `.uploads.json` está vacío: INC_000057 ya no está en la cola.
- 22:28: la W1 se había apagado con el proxy a medias y volvió a arrancar a las 22:22:58. La marca se quedó en ENSAMBLADO («retenido, unido pero sin cerrar»). `CierreIncidente.reanudar` está rehaciendo el proxy.
- Pendiente: mirar el % cuando aparezca el manifest de 058, con logcat `-s FalconServer` en directo.

## 2026-12-02 (3) — Subidas REACTIVADAS a producción (orden del usuario)

- Pedido literal del usuario: «reactiva las subidas a produccion, queremos desbloquear el control de los videos de la bodycam desde el telefono».
- Antes de tocar nada se avisó a Nexus, que respondió con estos riesgos:
  - si «Whisper primero» (`f130714`) no está desplegado, la transcripción de INC_000052 puede salir inventada;
  - en producción todavía no están su arreglo del BIND ni el GPS.
- `upload.conf` de la W1 vuelve al original: md5 `e5488887…`, apunta a `nexus.aeriaone.com`. Copia de la versión en pausa: `upload.conf.pausa-2026-12-02`.
- Pueden subir INC_000052, 054 y 055. INC_000051 y 053 tienen la marca «No» y no suben. Nada sale hasta que el móvil preste el token.
- La app instalada por el usuario hoy a las 16:11 (hora de la W1) ya lleva el progreso de subidas, GPS, 1080 con recorte y batería: sha256 `5602c2b8…`, compilada con Android Studio.

## 2026-12-02 (2) — Subidas: % en pantalla y en el móvil, avisos de fallo y pausa por SOS/PTT/directo. SIN INSTALAR

- **Pedido del usuario:**
  - ver el porcentaje de subida: en la bodycam solo el vídeo del momento, y la lista en el móvil;
  - que se informe de cualquier fallo;
  - averiguar si durante una subida se puede hacer SOS, PTT o grabar. Si no se puede, cancelar la subida y avisar en el móvil.
- **Averiguado:** en el código nada lo impide. Grabar es local. El SOS, el PTT y el directo van por Agora y comparten la red con la subida.
  - **Decisión propuesta y por confirmar:** en esos casos la subida se **pausa** entre bloques y sigue sola después, sin cancelarse. Cancelar dejaría el vídeo parado hasta que alguien lo reencolara.
- **Hecho:**
  - `ProgresoSubida.kt` (en memoria) y `ChunkedUploader.upload(enPausa, onPausa, onFallo)`. La pausa no cuenta como fallo.
  - `UploadService` marca uploading, retrying, paused, delivered, cancelled, rejected y failed.
  - Línea `UPLOAD_PROGRESS:INC:pct:estado[:motivo]`, enviada en cada cambio y cada 5 %, y campos `upload_state`, `progress` y `upload_error` en `UPLOADS`.
  - Contrato: upload-protocol.md §5.4, en aeria-contracts y en `docs/`.
  - En el panel de la unidad, una línea: UPLOAD 45% / NO NETWORK / PAUSED / UPLOADED (60 s) / UPLOAD PENDING / UPLOAD REJECTED.
- 132 tests en verde. APK `BodyCamBackups/W1_app_1.4_candidata_2026-12-02_TOR_subidas.apk`, sha256 `472cf0b1…b6cd`. Incluye lo de TOR.
- **Móvil:** encargado a aerianexusprototype-16 (pantalla UPLOADS y aviso de vídeo pendiente).
- **Sin probar en la W1.** Ojo: las subidas debían seguir en pausa, pero el usuario dice que se estaba subiendo un vídeo. No se ha mirado por qué.

## 2026-12-02 — TOR líneas 1, 10 y 21: PROGRAMADO con tests, SIN INSTALAR

Encargo del usuario a través de aeria-nexus (memoria `encargo-tor-2-dic`). Pasan 126 tests; `assembleDebug` termina bien.
APK `BodyCamBackups/W1_app_1.4_candidata_2026-12-02_TOR.apk`, sha256 `1d1772fe…30a5f6`, 74.050.522 B. No se ha instalado ni grabado nada.

- **Línea 1 (1080 exacto y 720):** `SpsRecorte.kt` reescribe solo la cabecera H.264 (el `csd-0` que va al `avcC`) con
  `frame_cropping` 4 líneas arriba y 4 abajo: se ve a 1920x1080 sin recodificar. Se comprobó que la W1 no mete SPS dentro del
  vídeo (INC_000051/52: solo NAL 5 y 1). Si el SPS no se entiende o el muxer no lo acepta, se graba como siempre (1088):
  el recorte nunca cuesta la evidencia. `RecordingProfile` gana `visibleHeight`; `CalidadGrabacion` guarda 1080 (por defecto)
  o 720 y se aplica al próximo armado. **Dónde se elige: sin decidir**; hoy solo un broadcast de debug por adb
  (`CALIDAD_GRABACION --es calidad 720`). El proxy pasará a 1280x720 en vez de 1264x720.
- **Línea 21 (batería):** «BAT nn%» en su propia línea bajo el contador REC (junto no cabe en el panel), rojo por debajo
  del 20 %. Se relee cada 30 s. No toca avisos ni la pregunta de subida.
- **Línea 10 (gps en STATUS):** `PosicionGnss.kt`, solo `GPS_PROVIDER`, `age_s` con el reloj monótono y redondeado hacia
  abajo, se omite sin posición, con más de 600 s, 0,0 o fuera de rango; solo si `canal != null` (v2). El receptor va
  encendido solo mientras hay teléfono enlazado. Permiso `ACCESS_FINE_LOCATION` nuevo: lo pide MainActivity como opcional
  (sin él, el servicio arranca igual y no va `gps`) y lo concede DeviceOwner en kiosco. Las coordenadas no se escriben en el log.
- **Sin comprobar:** que el decodificador de Nexus/navegador respete el recorte (lo normal), que el muxer de Android 9 acepte
  el `csd-0` reescrito, si `beidou_enable` tiene que estar a 1 para que haya posición, el tiempo hasta la primera
  posición bajo techo y el gasto de batería del GNSS.
- **Próximo:** que el usuario instale; conceder el permiso de ubicación en la W1 (diálogo o adb); grabar un vídeo corto
  en 1080 y otro en 720, sin nada sensible y con su permiso, y medir el SPS y el tamaño; mirar `gps` en el STATUS por v2.

## 2026-12-01 (2) — PIN al conectar la bodycam: PETICIÓN Y PROPUESTA, sin decidir ni programar

- **Pedido:** al conectar la bodycam por Bluetooth, pedir un PIN de 6 dígitos, por norma la placa. Pregunta si es mejor
  guardar las placas en la bodycam o consultarlas en la base de datos.
- **Leído en el código:** RFCOMM sin cifrado de enlace y `EXIGIR_CANAL_CIFRADO = false`: un teléfono **sin acreditar**
  puede mandar comandos como REC_START o REC_STOP (BIND y TOKEN sí piden teléfono acreditado). Ya existen la
  autenticación mutua con certificados, el canal cifrado v2 y el BIND firmado por el agente, comprobados **sin red**.
  El BIND dura como mucho 12 h, pero se suelta al cortarse el enlace.
- **La placa no sirve como secreto:** se ve en la pantalla, el proxy y la leyenda del directo. En Nexus es texto de hasta 50
  caracteres, no 6 dígitos (ejemplos: `36975`, `P-4471`). En el BIND la firma el agente, pero no la certifica Nexus.
- **Propuesta:** ni lista ni consulta. (1) Exigir teléfono acreditado, canal v2 y BIND válido antes de los comandos.
  (2) Pedir en el MÓVIL el PIN personal que protege la clave del agente; la clave firma el BIND. El PIN no viaja
  (iam-session.md §4.3) y la bodycam lo comprueba sin red. La placa solo identifica. Opcional: código aleatorio en la
  pantalla de la bodycam, para demostrar que se tiene delante.
- **Condiciones:** no volver a pedir el PIN por un corte breve si es el mismo teléfono y sigue el turno; los botones
  físicos, grabar y el SOS no dependen del PIN; un corte no para la grabación. Sin red, una baja no llega al momento.
- **Antes de exigirlo:** alinear las anclas de W1 y móvil y probar el emparejamiento v2; si no, se bloquearía el móvil. Sin
  comprobar: si el de hoy está acreditado y cuándo pide el PIN el móvil. Afecta a W1, móvil y contrato, y quizá a Nexus.

- **DECISIÓN DEL USUARIO (1-dic):** «usamos el pin personal, con codigo». La placa solo identifica. Falta enseñarle el
  plan antes de programar o exigirlo.
- **NORMA DEL USUARIO:** «las instalaciones las hago siempre yo». Dice que ha instalado HD2 con Android Studio; hay
  que comparar la versión instalada antes de probar.

### Plan del PIN y el código, y HD2 instalada (1-dic)

- **HD2 INSTALADA POR EL USUARIO** con Android Studio: sha256 `b0f44ddcc373e8bdcfe9d1884aa69dfd3332810b79ffbaf3436dd5302a2fe1f6`,
  73.025.487 B, 15:09:42 (hora W1). Frente a `d210bddf`, solo cambian `AndroidManifest.xml` (no se comparó campo a campo) y que falta
  `lib/armeabi-v7a/libwhisper_jni.so`, que la W1 no usa. Los `classes*.dex` son iguales. `firstInstallTime` sigue en el 22-nov;
  claves en el Keystore, subidas en pausa, cola `{}`, INC_000051 (con `no_subir`) y 52. Copia en
  `BodyCamBackups/prueba_2026-12-01/instalada_as.apk`. **Sin probar todavía en la W1.**

**Leído en el código (1-dic):** el móvil ya tiene un PIN de 6 dígitos, con 5 intentos y bloqueos cada vez más largos. `unlock()`
autoriza la clave del agente en memoria (`usoAutorizado`), pero **el Keystore no exige el PIN** (no usa
`setUserAuthenticationRequired`; D2 sigue abierta y no coincide con iam-session.md §4.3). Con la sesión abierta,
`atarAlAgente()` firma el BIND **sin volver a pedir el PIN**. Además, `FileServerService` (puerto 8080, por Wi-Fi) tiene
`EXIGIR_TOKEN_VISOR = false`, y la W1 atiende un solo cliente Bluetooth: uno sin acreditar puede ocupar la conexión.

**Plan propuesto (sin acordar ni programar):**
1. Conexión v2 (AUTH_* con certificados y canal cifrado). La W1 corta si no se completa en unos 15 s (valor por acordar).
2. El móvil pide el PIN con el mismo contador de intentos que el desbloqueo. El PIN no sale del móvil.
3. Solo a un teléfono acreditado, la W1 le muestra en su pantalla un código aleatorio de 6 dígitos: un solo uso, unos 60 s y
   3 intentos (por acordar). Se escribe en el móvil y viaja por el canal cifrado. No se guarda en logs.
4. Con el código correcto, el móvil firma el BIND y la W1 lo comprueba. Hasta entonces solo admite AUTH_* y los mensajes de
   código y BIND. Faltan por definir los nombres de los mensajes y la excepción para el alta de una unidad sin identidad.
5. Reconexión del mismo teléfono y agente en el turno (máx. 12 h): BIND nuevo con el nonce nuevo, sin repetir PIN ni código si
   la sesión del móvil sigue abierta. Se piden otra vez si cambia el teléfono o el agente, tras UNBIND, al caducar o al
   reiniciar la W1.
6. Los botones físicos, grabar y el SOS no dependen de esto. Un corte no para la grabación, y el código no tapa avisos ni
   la pregunta de subida.
7. También hay que proteger el puerto 8080 (vista previa, listas y descargas), sin romper la descarga del móvil.
8. Orden: comprobar el v2 real y las anclas; acordar el contrato; programar con la exigencia apagada y tests; instalar las
   dos apps (lo hace el usuario); probar; y hacerlo obligatorio con su OK. Nexus: bajas sin red, auditoría y D2.

**Revisión del móvil y comprobación en la W1 (1-dic, solo lectura; nada programado):**
- **v2 ya funcionó con la W1 real (deducido del código):** `LIVE_START` solo se admite con teléfono acreditado y canal cifrado, y
  es la única vía hacia `DirectoSupervision.iniciar()`. Los directos del 1-dic (uno con `LIVE_OK` a las 14:51) indican que el
  teléfono usado completó AUTH v2. **No demuestran el BIND** ni que otros teléfonos valgan. La causa de
  `cifrado: no, token: false` sigue sin aclarar: AGTOKEN y AGKEY salen tras BIND_OK y el registro en Nexus, y puede que Nexus
  no los mande.
- **SOS tras reiniciar la W1:** `AgoraCredenciales` está solo en memoria y la W1 entra a Agora con el token y la clave que
  tenga. Si Agora exige token o el canal va cifrado y faltan hasta el BIND, el SOS podría no emitirse o no verse. Hay que
  resolverlo ANTES de exigir el BIND. Hoy AGTOKEN y AGKEY ya piden teléfono acreditado y canal v2, pero no BIND en la W1.
- **Wi-Fi, puerto 8080:** en DEBUG (lo instalado) se sirven **sin token** las listas, los archivos de grabaciones e incidentes,
  `/status` y `/preview`. En release solo `/preview/stream`, que con `EXIGIR_TOKEN_VISOR = false` también abre sin token.
  Es HTTP sin cifrar. Leído en el código, sin probarlo en la red. El móvil solo usa `/preview/stream`.
- **Móvil, según su sesión:** pedir el PIN antes de conectar. `lock()` suelta la cámara y, con el plan actual, obligaría a
  repetir PIN y código. Antes de exigirlo: corregir la carrera que manda SOS_TONE y UPLOAD_LIST en claro, cerrar en vez de
  seguir en claro, espaciar reintentos (ahora 1 s), reenviar TOKEN, SOS_TONE y UPLOAD_LIST tras BIND_OK, dar un STATUS
  mínimo cifrado para el SOS y evitar el corte a los 12-15 s, que LIVE_START espere al BIND y ajustar los plazos (el
  móvil deja el AUTH a los 6-9 s).
- **Código:** 90 s para empezar, 3 intentos que no se reinician al reconectar, solo para esa conexión y ese teléfono. Las 12 h
  cuentan desde el código con reloj monótono. El primer BIND fija el agente. Falta resolver `sos_only`, varias cámaras
  y el alta de una unidad (no dejar comandos normales abiertos).
- **Decisiones del usuario, cuando responda Nexus:** si se repite un PIN recién usado, si se repiten PIN y código tras
  cualquier bloqueo, qué se permite con `sos_only` y qué STATUS se da antes del BIND.

- **Corrección del móvil (leída por su sesión en el código local y el contrato; aquí no se ha comprobado):** la espera de AGTOKEN
  y AGKEY no la impone solo el móvil. Con `bwc_id`, `POST /api/agora/token` exige una atadura activa y vigente en Nexus; si no,
  403 `binding_invalid` (sos-and-proxy.md §2.7). Mandarlos antes del BIND en la primera conexión exigiría cambiar también el
  servidor y el contrato. Una atadura anterior quizá sirva al reconectar, pero no está acordado ni cubre todos los casos. El
  registro y la petición necesitan red: **el BIND sin red no garantiza el acceso a Agora ni, por tanto, el SOS**. Probar el
  SOS tras reiniciar la W1, con y sin red. Decisión del usuario, con la revisión de Nexus. Nada programado.

**PLAN FINAL DEL PIN Y EL CÓDIGO, presentado al usuario el 1-dic (SIN APROBAR; nada programado):** recoge las revisiones del móvil
y de Nexus y sustituye al primer plan donde no coincidan.
- **Comprobado en la W1 (lectura de código, sin tests):** (a) UNBIND: el móvil firma con la clave del AGENTE y `procesarAtadura`
  comprueba con `certificadoDelTelefono`, así que debería dar UNBIND_FAIL. (b) La W1 no compara el CN del certificado con el deviceId de
  AUTH_HELLO ni con el device_id del BIND. El móvil actual ya manda su CN como deviceId, así que exigirlo debería ser compatible
  (sin CN manda `DESCONOCIDO` y se rechazaría). `retirarSiNoEsDe` usa el deviceId declarado. (c) v1 permite BIND sin cifrar.
- **Nexus:** dos BIND seguidos del mismo agente, teléfono y cámara usan la misma fila y se pierde el declaration_id anterior
  (reproducido por Nexus en memoria). Puede afectar a la atribución de lo grabado antes. El OK se pide en la sesión de Nexus.
- **Fase 1, sin exigir nada:** W1: corregir (a) y (b), y cerrar en debug las listas, los archivos, `/status` y `/preview` del 8080, tras
  revisar qué herramientas los usan. Nexus: una fila por declaration_id. Móvil: cierres sin volver al modo en claro, carrera de
  SOS_TONE y UPLOAD_LIST, y reintentos. Tests en los tres. El token de `/preview/stream` se acuerda con el móvil en la fase 2 (los visores sin token fallarían).
- **Fase 2, acordar contrato:** mensajes del código, versiones, STATUS mínimo cifrado, LIVE_START a la espera de BIND, alta,
  auditoría, bajas y permiso de SOS.
- **Fase 3, programar con la exigencia APAGADA.** El usuario instala las dos apps. Probar BIND, UNBIND, cortes, reinicio,
  caducidad, cambio de agente y SOS con y sin red. **Fase 4:** hacerlo obligatorio, con su OK y una forma segura de volver atrás.
- **Recomendaciones para que decida el usuario:** (1) pedir el PIN en la primera conexión aunque se acabe de desbloquear. (2) En un
  bloqueo normal, solo el PIN de la app, sin repetir el código ni el PIN de conexión (cambia `lock()`). Todo otra vez tras 5
  fallos, cierre de sesión, fin de turno, cambio de móvil o agente, 12 h o reinicio de la W1. (3) sos_only: sin BIND nuevo, solo
  SOS con un permiso limitado. (4) Antes de autorizar, STATUS v2 solo con unit_id, stream_uid y estado del SOS; sin recording,
  así que el relé de las gafas espera. (5) D2: de momento, el PIN de la app, aclarándolo en §4.3, y estudiar el Keystore. (6) 12 h como
  máximo y, después, lista de bajas firmada. (7) SOS: usar la atadura anterior si sigue vigente; si no, permiso limitado y, mejor,
  canal propio. No exigir el PIN ni activar token o cifrado de Agora hasta probarlo.
- **«token: false» y «cifrado: no»** (Nexus, deducido): el token del directo viene de Nexus en el latido y no depende del BIND;
  apunta a que falta AGORA_APP_CERTIFICATE. «cifrado: no» solo dice que la W1 no tenía clave vigente; no se sabe por qué.

**CORRECCIÓN DEL PLAN FINAL (1-dic, tras el móvil; SIN APROBAR). La decisión 2 cambia:**
- `lock()` es el CIERRE DE SESIÓN, no el bloqueo de pantalla: apagar la pantalla o salir de la app no lo llama. Si muere el proceso
  no pasa por `lock()` ni manda UNBIND, pero hay que desbloquear. **Nueva pregunta 2:** si la app se reinicia durante el turno,
  ¿basta con desbloquearla o se repite el código? Recomendación: desbloquear con el PIN, sin código, si la W1 reconoce al mismo
  teléfono y agente con un BIND nuevo dentro de las 12 h. Tras `lock()` (incluidos los 5 fallos con sesión), PIN y código.
  Con esta propuesta no hay que cambiar cómo `lock()` suelta la cámara.
- **UNBIND:** al caer el enlace, la W1 pone `binding = null` y llama a `AgenteDeServicio.soltar()` (leído en `handleClient`), lo que
  puede ocultar el UNBIND_FAIL. Si la autorización del código sobrevive a los cortes, un UNBIND fallido o perdido no debe dejarla
  vigente: el móvil corta a los ~300 ms y puede que no llegue. Hay que resolverlo en la fase 2. Tests de la fase 1: uno válido y otro
  con la clave del terminal, que debe rechazarse.
- **Hilos en el móvil:** comprobar el PIN fuera del hilo principal y hacer el cierre (`lock()`) en el principal.
- **Pendiente del móvil:** si `identidad.deviceId` (BIND) puede ser distinto del CN. Hasta saberlo, no exigir la coincidencia.

**SEGUNDA CORRECCIÓN DEL PLAN FINAL (1-dic, tras el móvil; SIN APROBAR). Cambian la decisión 4 y la fase 1:**
- **Identidad:** el device_id del BIND puede no ser el CN (tras el alta hasta reiniciar, CN sin `DEV-`, simulador). Fase 1 en la W1: solo
  CN = deviceId de AUTH_HELLO, comparando el valor leído del certificado. **CN = device_id del BIND: no exigirlo** hasta que los
  móviles tengan instalado su cambio.
- **Fase 1 del móvil:** solo la carrera y los reintentos. **No cerrar cuando falle AUTH:** dejaría sin cámara al piloto y a los móviles sin
  certificado o con las anclas desalineadas. Cierre con interruptor apagado hasta la fase 4. Seguir en claro con RECHAZADO es un
  riesgo: adelantarlo lo decide el usuario en la sesión del móvil.
- **Decisión 4, nueva recomendación:** STATUS mínimo cifrado, solo tras AUTH v2, con unit_id, stream_uid, estado del SOS **y
  recording**. Sin recording, el móvil cree que la W1 no graba: podría cerrar la sesión si caduca la credencial, dar una presencia
  errónea y no reactivar las gafas. Se revela a un móvil acreditado si la W1 graba. El corto intervalo hasta el primer STATUS
  sigue igual. Falta concretar el campo del SOS: hoy el móvil lee `streaming`, que pondría a grabar las gafas antes del BIND.
- **Reinicio de la app:** desbloquear, AUTH v2 y que la W1 diga, cifrado, si falta el código. Si no, BIND nuevo sin ampliar las 12 h.
  Si falta: cortar sin reintentar, pedir el PIN y volver a conectar. Hoy, tras reiniciar la app, conecta el agente.
- **UNBIND perdido:** la W1 no sabe que se cerró la sesión y el mismo agente podría volver sin código. Cerrarlo en la fase 2.
- **sos_only:** el móvil tiene que bloquear expresamente el BIND nuevo; sin red quizá no sepa que la sesión está restringida.

- **Nexus corrigió `declaration_id` EN LOCAL, con el OK del usuario en su sesión** (sin commit ni despliegue; no cubre el PIN ni la
  W1): una fila por id, conserva las anteriores y las sesiones ya no dependen de la atadura con la cámara. Según Nexus, 640
  tests con SQLite; sin probar con PostgreSQL, registros simultáneos ni aparatos. No recupera lo ya perdido. La W1 no cambia.
- **Nexus, sobre el plan:** en sus altas, CN y device_id coinciden (no cubre otras CA ni datos antiguos del móvil). Acepta `recording` como
  sí/no tras AUTH v2; si falta, el móvil debe tratarlo como desconocido. El SOS, en un campo aparte de `streaming`, cuando el móvil
  sepa leerlo. Tras un UNBIND sin UNBIND_OK, el móvil guardaría el cierre y lo enviaría antes de otro BIND (no protege de una app
  manipulada: queda el límite de 12 h). sos_only: la W1 podría pedir una autorización corta firmada por Nexus. Fase 2, SIN APROBAR.
- **«Empezar de cero»:** Nexus recomendará al usuario terminar el turno y volver a conectar tras el despliegue. NO retirar, reinstalar
  ni borrar datos de la W1. Antes, revisar las subidas pendientes del móvil y Whisper.

## 2026-12-01 — Directo en HD: programado, SIN INSTALAR ni probar con Agora

- **Orden recibida por Nexus** (el usuario la dio allí): ver el directo en HD. Norma: informar del coste, sin frenar por él.
- **Cambio:** flujo grande por defecto de 1280x720, 12 fps y 1500 kbps, también en release según el código. El
  pequeño (320x180) y el SOS no cambian. `360` se mantiene en debug para comparar. VistaPreviaGl reserva unos
  5,5 MB más en dos búferes, más la textura, aunque no haya directo. Sin medir en la W1.
- **Tests:** `PerfilDirectoTest` (4, con Robolectric). 3 mutaciones (alto, bitrate y perfil 360) hacen fallar
  alguno; código restaurado. 105 de 105. No se ha compilado ni probado release.
- **APK debug:** `W1_app_1.4_candidata_2026-12-01_HD.apk`, 74.424.288 B, sha256
  `03b7eee38c09f00b4113eec2ad2776615f22d4f65240399f96e658dfc2749f4d`, certificado `d3cd018c…`. De 166 entradas,
  solo cambia `classes4.dex` frente a `a62c6ef1`. **Incluye también el arreglo parcial de Whisper.**
- **Riesgo por medir:** la lectura local dio 11,99 fps (29-nov, sin Agora), pero el cálculo da 249k bloques/s con la
  grabación y los dos flujos, y el codificador anuncia 245k. Falta un directo real: lo que envía, calor y evidencia.
- **La W1 no estaba conectada:** ni la versión instalada ni la pausa se han comprobado hoy. Había un A56; no se tocó.
- **Permisos:** el límite de Agora es del usuario en esta ventana («ni uses Agora todavía»); se le ha pedido aquí
  que lo confirme. Instalar y grabar, aparte. Siguen igual: sin reanudar subidas, borrar ni hacer commits.

- **Nexus revisó la APK HD `03b7eee3` sin pedir cambios.** No repitió las mutaciones. No autoriza a instalar ni a usar Agora.
- **Imagen sin cifrar (solo debug):** `volcarFotograma()` guarda el primer fotograma de cada directo en
  `getExternalFilesDir(null)/directo/primer_fotograma.png`. El siguiente directo **sobrescribe** el anterior. Antes de
  probar: avisar al usuario, apuntar a algo sin datos sensibles y mirar si ya hay uno. No borrarlo sin su OK.
- En la prueba, anotar también los fotogramas empujados y rechazados.

- **PERMISO DEL USUARIO, en esta ventana (1-dic):** «autorizo las pruebas del directo con Agora». No incluye instalar
  `03b7eee3`, grabar, borrar ni reanudar las subidas. También confirmó que «batch» es **badge number**.

### Prueba del directo, en curso (1-dic, hora de la W1)

- **W1 comprobada:** `af4e568c`, `enabled=false` (116 B; los 102 B originales, con su md5), cola `{}`, solo INC_000051
  y 52, e INC_000051 con `no_subir`. No había ningún incidente nuevo.
- **Al conectarla ya había un directo a 360p** y el Bluetooth de la W1 estaba encendido. No lo abrimos ni lo cortamos
  nosotros. Terminó solo (`timeout`) a las 14:47:24: 900 s, 10.787 fotogramas y 0 rechazados; audio, 44.990 bloques
  y 0 rechazados. **No se sabe si el móvil subió algo en ese rato.**
- **Referencia de 360p, solo del último minuto** (no se conservaba más log): 640x360 en todas las muestras, 11-12 fps, 560 kbps de
  mediana enviados (202-1444), objetivo 499, 0 % de pérdida, codificador por hardware, `adaptacion` 0 o 2 (sin
  interpretar) y 40,6-41,3 °C. Logs en `BodyCamBackups/prueba_2026-12-01/`.
- **14:47:40: perfil 720 elegido** para el próximo directo; caduca a los 15 min. No abre nada ni usa Agora. El control
  de tiempo del script no funcionó (no pudo leer la fecha); el log ya mostraba el cierre y la app rechaza el cambio
  durante un directo.
- **Imagen sin cifrar:** ya había un `primer_fotograma.png` (14:32, 376.785 B). El próximo directo lo reemplaza: avisar
  antes al usuario.
- **Sin saber:** si terminaron los despliegues de `f130714` y `dfb0e33` (leyenda, también en origin/main según Nexus),
  y si el móvil tiene subidas pendientes. El usuario decide si abre el directo HD antes de saberlo.

### Directo en HD medido, primeros 2 min 15 s (1-dic)

- El usuario eligió abrirlo ya (opción A). Literal: «abierto, se ve mejor, pero si podemos mejorarla seria lo optimo, dile a Nexus
  que la imagen hay que rotarla 90 grados a la derecha». No dio los datos de abajo a la izquierda del panel.
- **Lo que envía la W1** (`lvgocxQlQby2AIWlWeNq`, `af4e568c` con el perfil 720): 68 muestras, todas 1280x720; 12 fps y
  1318 kbps de mediana (0-1674; hay muestras a 0), objetivo 1497; pérdida 0 %, hw=1 en 67 de 68, 1612 empujados y 0 rechazados.
  Batería a 42,3 °C. Segmentos cada 15 s, pero **sin analizar los fps ni los huecos de la evidencia**. Falta la prueba larga.
- **GIRO, encargado a Nexus:** 90° a la derecha respecto a lo que se ve ahora, solo en `target=bodycam`, sin girar la leyenda ni
  los controles. La W1 ya envía `rotation` 180 (sensor 90 + 90). **Corregirlo en UN solo sitio** (panel o W1) para no
  girarlo dos veces. La evidencia no cambia.
- **Seguridad, por aclarar:** el log del directo dice `cifrado: no, token: false`. Preguntado a Nexus si es lo previsto.
- **Calidad:** la vista previa sale a 1280x720; pedir 1080p al codificador no añade detalle. Se preparan en debug más kbps y más fps.

- **APK HD2 (debug, SIN INSTALAR):** `W1_app_1.4_candidata_2026-12-01_HD2.apk`, 74.424.269 B, sha256
  `d210bddfd862205e55c4c7d290e4423451c92e49586706ada14e76cb5dfa672f`, certificado `d3cd018c…`. Sustituye a `03b7eee3`: solo
  cambia `classes4.dex`. Añade en debug `720_2500` (12 fps, 2500 kbps) y `720_15` (15 fps, 2500). **El valor por defecto
  sigue en 720p, 12 fps y 1500 kbps.** 106 tests bien, sin mutaciones nuevas. Falta la revisión de Nexus. También lleva Whisper2.
- **Directo HD, hasta las 14:55:12 (3 min 40 s, aún abierto en esa lectura):** 109 muestras a 1280x720, 12 fps y 1322 kbps de
  mediana, 0 % de pérdida, 2599 empujados y 0 rechazados. **La batería pasó de 42,3 a 43,3 °C.**

### Giro: posible deformación (hipótesis de Nexus, SIN CONFIRMAR) — NADIE PROGRAMA EL GIRO TODAVÍA

- **Hipótesis:** si la matriz de SurfaceTexture incluye los 90° del sensor, `dibujar()` estira una escena vertical hasta
  llenar 1280x720. En ese caso, vista como sale ahora, un círculo sale unas 3,16 veces más ancho que alto. Girar en
  el panel no basta y más kbps no recuperan el detalle. Leído aquí: el shader aplica la matriz y
  `applyPreviewTransform` solo gira, sin ajustar la escala. Es compatible, pero no lo demuestra. El 22-nov se apuntó a una pared.
- **Para confirmarlo:** algo redondo, de frente y sin datos sensibles (lo que vea el usuario o una captura de Nexus).
  Copiar o ver `primer_fotograma.png` necesita su permiso. Si el círculo conserva la forma, Nexus gira en el panel.
- **Si se confirma:** Nexus propone corregirlo solo en la W1, en el dibujo al FBO, con `rotation=0`. Comprobar
  el sentido y el efecto espejo con un patrón asimétrico y un círculo. Sin tocar la pantalla, la evidencia ni el SOS. El
  usuario pidió el giro en Nexus: decide él. Necesitaría otra APK (con los perfiles de HD2) y permiso para instalarla.
- **HD2 `d210bddf`: revisada por Nexus, sin correcciones.** Esperar a aclarar la geometría antes de instalar.
- **Sin cifrado ni token:** según Nexus, puede ser lo previsto (las dos opciones vienen apagadas en settings.py), pero
  no está comprobado y no se descarta un fallo. Nada sensible en el directo. No cambiar nada; Nexus propondrá un plan.
- **Directo HD hasta las 14:57:03 (aún abierto en esa lectura):** 151 muestras a 1280x720, mediana de 12 fps y 1334 kbps,
  0 % de pérdida, 3924 empujados y 0 rechazados. Batería (primera muestra de cada minuto, 14:51-14:57): 42,3 / 41,9 / 41,9 /
  42,3 / 42,9 / 43,4 / 43,9 °C; después, 43,8. Subidas en pausa. Evidencia sin analizar.

### Directo HD de 15 min COMPLETO; giro y forma, EN EL PANEL (1-dic)

- **Resultado** (`lvgocxQlQby2AIWlWeNq`, `af4e568c` con el perfil 720): terminó solo a las 15:06:32 (`timeout`), tras 900 s.
  **10.733 fotogramas (11,93/s) y 0 rechazados**; audio, 44.994 bloques y 0 rechazados. 262 muestras conservadas, todas a
  1280x720, con medianas de 12 fps y 1330 kbps (objetivo 1497; máximo 2135) y 0 % de pérdida. Solo la primera baja de 10 fps
  (0, al arrancar). hw=1 en 261 de 262. `adaptacion` 0 en 222 y 2 en 40, sin interpretar.
- **Batería:** 42,3 °C en la primera muestra, **máximo leído de 46,3 °C** y 44,9 °C en la última. Conectada por USB. El log solo
  conserva unos 90 s: **faltan unos 6 min (14:57-15:02) y 28 s hacia las 14:55**. No prueba qué pasa con más calor o sin USB.
- **Evidencia SIN MEDIR:** en el log conservado, el anillo cambia de segmento cada 14,97-15,04 s. Eso no demuestra los fps ni
  que no haya huecos: hace falta grabar, con permiso. Tampoco hay datos del panel. Subidas en pausa y ningún incidente nuevo.
- **GIRO Y FORMA: los corrige el PANEL; en la W1 NO cambiar el giro, la matriz ni `rotation`.** Según Nexus, el usuario dijo allí
  «el objeto se ve deformado pero porque la pantalla es horizontal y girada, ya esta girada 90 grados? voy a hacer deploy para ver
  los cambios». Nexus ha programado `fixBodycamFrame` (solo `target=bodycam`: 90° a la derecha y estirar a 16:9) en local; el
  usuario hace el commit y el despliegue. Sin probar con vídeo real. La causa no está demostrada y el panel no recupera detalle.
- Si algún día se corrige en la W1, quitar `fixBodycamFrame` A LA VEZ. Antes de `720_2500`, ver la imagen ya corregida.
- **Para el próximo directo:** volver a elegir el perfil 720 cuando el usuario avise y enfocar algo redondo.

## 2026-11-30 (8) — Leyenda en el directo de Nexus: ENCARGADA A NEXUS, sin cambios en la bodycam

- **Pedido del usuario:** ver en el directo la leyenda de la bodycam, con fecha, GPS, «batch number» (se entiende
  **badge**, por confirmar) y apellidos.
- **Leído:** la leyenda de la pantalla y del proxy lleva nombre, rango y placa, sin fecha ni GPS. La app de la W1
  no lee su posición; la de Nexus viene del móvil. `GET /api/presence/` ya da rango, placa y posición, pero
  `LiveViewGrid` solo muestra el nombre y el destino.
- **Propuesta:** dibujarla en el panel, encima del vídeo, sin otra APK ni más calor en la W1. No queda dentro del
  vídeo. La fecha es la del panel; el GPS, el del móvil, con su antigüedad. Guardado también en la memoria de Nexus.
- La prueba de la transcripción no cambia: `a62c6ef1` sigue sin instalar y las subidas, en pausa.

- **Leyenda:** Nexus la tiene hecha en local, sin commit ni despliegue, y probada con datos simulados y una
  maqueta; falta la página real y el vídeo. Sale en todas las casillas de la vista en vivo, también las del
  teléfono, pero no en `SosLiveViewer`. El usuario aún no ha confirmado que «batch» sea la placa: avisar a Nexus.

## 2026-11-30 (9) — NO REANUDAR LAS SUBIDAS: «Whisper primero» está en origin/main

- **Aviso de Nexus:** el commit `f130714` se subió el 30-nov a las 00:30 y lanza el despliegue. **No se sabe si
  terminó ni qué versión está en uso.** Corrige lo que nos dijo antes de HEAD.
- Si está en uso, un `complete` con texto inventado puede entrar en un informe y evitar Video Indexer, y
  `no_speech` también lo evita (salvo que la grabación ya esté indexada).
- **Las subidas no se reanudan, ni siquiera al cerrar la prueba,** hasta saber qué versión está en uso y qué decide
  el usuario. Afecta sobre todo a INC_000052 («Yes»): sin la marca, podría subirse al quitar la pausa.

## 2026-11-30 (7) — Transcripción: ARREGLO PARCIAL EN EL CÓDIGO, SIN INSTALAR; filtro de silencios descartado

- El usuario confirmó que la voz se oye bien en los dos vídeos y **aprobó el arreglo**. No pidió borrar las
  pruebas: se conservan. **Subidas en pausa.**
- **Hecho:** `n_max_text_ctx = 0` en `whisper_jni.cpp` y `Repeticiones.kt`, que avisa en el log (sin el texto) si
  hay 4 o más segmentos iguales seguidos. **No quita nada.** No cambian el JSON, `status` ni el modelo.
- **Filtro de silencios: DESCARTADO, sin programar.** Con voces de Windows sobre ruido a -60 dB, Whisper entiende
  bastante una voz solo 3 dB por encima del ruido. Con +10 y +8 dB, el filtro llega a quitar 19,5 de 20,9 s de esa
  voz; con +6 dB, 2,6 s. Con +4 dB no perdió voz en estos casos, pero INC_000052 se transcribe entero. No cumple
  «ante la duda, transcribir». `no_speech_prob` sale siempre 0,00 (también en silencio) y no sirve.
- **Antes y ahora en el PC, sin filtro** (10 audios; palabras mal o perdidas / añadidas). Ninguno empeora:
  INC_000052, de 62/146 a 46/96; voz -35 dB, de 42/154 a 8/103; -48, de 46/158 a 10/104; -52, de 45/156 a 7/100;
  -55, de 51/158 a 14/100; -57, de 55/167 a 23/100; viento flojo, de 71/167 a 3/99; viento, 4/7 igual; inglés
  (idioma fijado), 0/1 igual; todo silencio, 0/199 igual. INC_000051 se miró aparte: sin contexto inventa más.
- **SIGUE FALLANDO:** inventa frases en los silencios (unas 100 palabras en varios audios) y el log solo avisa de
  las que se repiten 4 veces o más. `complete` sigue sin significar que el texto sea fiable.
- **Límites:** voces sintéticas y ruido creado, sin calle real, susurros ni voces solapadas; solo español e
  inglés, con el idioma fijado. x86, no la W1. El tiempo y el calor están sin medir con este cambio.
- **Tests:** 101 de 101 (6 nuevos). Las 5 mutaciones de `Repeticiones` hacen fallar algún test. El cambio de C++ no
  tiene test automático: se comprobó con la prueba del PC. **APK candidato, SIN INSTALAR:**
  `BodyCamBackups/W1_app_1.4_candidata_2026-11-30_Whisper.apk`, 74.035.414 B, certificado `d3cd018c…`, sha256
  `921c24c3e1668be86a12dbdc632417d6490c2c0e2bf5ba9efcdaa077e7b0c7ff`. Cambian las dos librerías de Whisper.
- **Siguiente opción, SIN APROBAR:** un detector de voz entrenado (whisper.cpp admite Silero VAD). Hay que descargar
  un modelo, medir cuánta voz pierde y acordarlo con Nexus. **Falta:** permiso para instalar y probar en la W1.

- **Corregido tras la revisión de Nexus:** un fallo al buscar repeticiones podía poner `failed` en una
  transcripción terminada (no reproducido). Ahora va en su propio `runCatching`. 101 de 101 tests; ese fallo no
  tiene test propio. **APK candidato nuevo, SIN INSTALAR (sustituye a `921c24c3`):**
  `BodyCamBackups/W1_app_1.4_candidata_2026-11-30_Whisper2.apk`, 74.035.410 B, certificado `d3cd018c…`, sha256
  `a62c6ef106224c14db2b9859f639b0c9354d426b2a4d9ddd40e415c40c671ee1`. Frente a `921c24c3` solo cambia
  `classes4.dex`. Nexus revisó `921c24c3`; falta que revise este.
- **«Ninguno empeora» vale solo para esos 10 audios:** INC_000051 no está y, sin contexto, inventa más.
- **Prueba en la W1, SIN APROBAR:** comprobar antes la pausa, que no haya nada en curso y la app instalada. Nexus
  pide instalar con -r desde BodyCamBackups, no con Android Studio: lo decide el usuario. Una grabación con texto
  conocido, silencio y voz normal y baja; «No» al acabar. No tocar INC_000051 ni INC_000052.
- **Silero VAD:** no descargar nada. Primero, una propuesta: origen, licencia, tamaño, cómo medir la voz perdida y
  qué hacer ante la duda.

## 2026-11-30 (6) — Transcripción: FALLO REPRODUCIDO EN EL PC, arreglo propuesto y SIN PROGRAMAR

- **Pérdida confirmada:** el usuario dio el texto que leyó (preámbulo de la Declaración Universal). En la W1, los
  28 «¿Qué es el que me gusta?» de INC_000052 ocupan el sitio de casi todo el primer párrafo.
- **Prueba:** el mismo whisper.cpp y modelo de la app, compilados en WSL con AVX2 y sin instalar nada; `es` fijado
  solo en la prueba. Audio extraído con Windows (no con `AudioPcm`). Los cortes coinciden con los de la W1 (59,15 y
  55,55 s). Salen las mismas 28 repeticiones y el mismo hueco.
- **Causa (por el código y la prueba):** `no_context=true` solo borra el contexto al empezar cada `whisper_full()`;
  dentro de un bloque de unos 60 s, cada parte recibe el texto de la anterior. Con `n_max_text_ctx=0` reaparece
  casi todo el párrafo, pero Whisper **sigue inventando frases en los silencios**; en INC_000051 inventa más.
- **Silencios:** con un filtro de prueba por energía (ruido = percentil 20, +10 dB, margen de 1 s), desaparecen las
  frases inventadas en los dos vídeos. Errores por palabra en INC_000052: W1 126 %; PC igual que la W1, 124 %; sin
  contexto, 85 %; sin silencios, 35 %; las dos cosas, 34 % (las inserciones pueden pasar del 100 %). Con el
  filtro, quitar el contexto casi no cambia el total, pero evita que una frase inventada pase a la parte siguiente.
- **CORRECCIÓN sobre INC_000051:** «¡Vamos a ver!» (segundo 30) parece **inventado**: en el PC cambia con los
  ajustes y desaparece al quitar silencios. **No vale como prueba de que la detección del idioma mejore.** Su voz
  clara va de unos 79 a 104 s. La pista de que `IdiomaPorVoz` acertó es solo el `es`.
- **Límites:** dos vídeos, una voz y un umbral elegido con ellos. El umbral puede quitar voz baja (**pérdida de
  evidencia**) y aún no se sabe cómo funciona con ruido, viento o varias voces. Un 34 % de errores sigue siendo
  alto: el modelo tiny no da un texto fiable. `status=complete` no avisa de nada de esto.
- **Propuesta, SIN APROBAR:** (1) `n_max_text_ctx=0`; (2) no transcribir los tramos claramente sin voz, con umbral
  prudente y sin cambiar los tiempos del vídeo; (3) detectar frases repetidas. Cómo avisarlo en el JSON, y el
  modelo, se acuerdan con Nexus. Hay que revisar el móvil, que usa la misma versión de Whisper.
- **Audio sin cifrar:** también hay WAV y textos en el scratchpad de la sesión (`*.wav` y `wt/*.txt`). **Borrarlos
  con las demás copias.** Herramientas, sin audio, en `BodyCamBackups/herramientas_whisper_pc/` (las rutas de los
  scripts apuntan al scratchpad). **Subidas en pausa.**

- **Respuesta de Nexus** (solo lectura, sin repetir las pruebas): en local, sin desplegar, una transcripción
  `complete` entra en el informe y puede evitar Video Indexer, y la pestaña Transcript no avisa de su fiabilidad.
  Recomienda no desplegar ese cambio hasta decidir. En HEAD no encontró código que las use; no miró producción.
  El móvil tiene los mismos ajustes de contexto: mismo riesgo, sin reproducir. Le pide a su sesión que lo revise.
- **Para el arreglo:** si el filtro quita toda la voz, saldría `no_speech` y Nexus (en local) tampoco usaría
  Video Indexer: ante la duda, transcribir. Probar con voz baja, ruido, viento, varias voces e idiomas; medir la voz
  perdida aparte del texto inventado; no ajustar y validar con los mismos vídeos. Quitar el contexto por sí solo no
  es el arreglo, y detectar repeticiones no ve los huecos. El JSON, `status` y el modelo no cambian sin acuerdo.
- docs/ igualado al estado nuevo del contrato. **Avisar a Nexus cuando se cierre la prueba:** la instalación del
  móvil espera a eso.

## 2026-11-30 (5) — Versión del «No» INSTALADA en la W1; SUBIDAS EN PAUSA, falta grabar

- **La instaló el usuario con Android Studio** a las 02:00:05 (hora de la W1), antes de la pausa, con 0 incidentes.
  sha256 `af4e568c131c60df3bca169d7a8298c17f35648c394c5d0c054564464c97663e`, 73.023.489 B, certificado
  `d3cd018c…`. Frente a `2f9412f1` solo cambian `AndroidManifest.xml` (sin comparar campo a campo) y que falta
  `lib/armeabi-v7a/libwhisper_jni.so`, que la W1 no usa. `firstInstallTime` sigue en el 22-nov y las claves siguen
  en el Keystore (no se ha probado a firmar). En las líneas revisadas del log no hay cierres inesperados.
- **SUBIDAS EN PAUSA:** `enabled=false` al final de upload.conf (una sola línea; el resto conserva el md5
  `e5488887…`). **Hay que restaurarlo** tras borrar las pruebas con el OK del usuario.
- **AGORA:** al arrancar, la app entra sola en `falcon_group_channel` para escuchar la radio
  (`BtServerService` → `LivestreamService.escuchar`). Ya pasaba en HEAD. A las 02:00:14 vio a otro participante
  (740967653, sin identificar). Se dijo al usuario que la prueba no usaría Agora: **era incorrecto**. Con el Wi-Fi
  de la W1 encendido se conecta, y reiniciar la app la vuelve a conectar. Falta que decida si lo apaga.
- **Wi-Fi y radio:** el usuario decidió no cambiar nada adicional. Las pruebas del directo siguen sin autorizar.
- **Grabación 1 (INC_000051, «No»): BIEN.** El usuario vio la pregunta enseguida y nada raro. Pregunta abierta a
  las 02:11:17.079, 36 ms después de cerrarse la captura; «No» a las 02:11:22. `Muestras(video=2580, audio=5032)`.
  Vídeo de 86.478.219 B y 107,35 s (64,6 s entre disparo y parada); su sha256 coincide con el manifest. Ensamblado
  a las 02:11:32 y cerrado a las 02:13:28. Proxy en 113 s. Batería: 38,9 °C al acabar y 39,9 °C tras reiniciar.
- **El bloqueo actuó en la W1:** al cerrarse el vídeo y al acabar la transcripción, el log dice «sin un «Sí» — no
  se sube». `startIncident` y `startTranscript` miran la marca antes que nada, así que no depende de la pausa. Lo
  que la pausa no deja probar es `resumePending()` con las subidas activas.
- **Idioma:** `es` (0,88); el usuario habló en español (números, objetos y una dirección). Primer segmento en el
  segundo 30 del vídeo. Acabó 163 s después de parar (147 s de proceso). Es un solo caso. El texto recoge parte,
  con errores («ordinateur»). No se conservó la línea del log con los tramos elegidos.
- **Reinicio de la app** (`am force-stop` y abrir MainActivity; PID 16929 → 20493): la marca sigue, los 10
  ficheros tienen el mismo sha256 y `.uploads.json` sigue vacío. La radio volvió a entrar en el canal. No es un
  apagado real. Logs y huellas en `BodyCamBackups\prueba_2026-11-30\`.
- **Grabación 2 (INC_000052, «Yes»): pregunta, marca y cierre BIEN.** Pregunta a las 02:20:03.978 y «Yes» a las
  02:20:08.035; la marca se quitó 1 ms después. La de INC_000051 sigue puesta. La pausa frenó los tres intentos
  («Yes», cierre y fin de la transcripción) y no se envió nada. `Muestras(video=2497, audio=4867)`, 83.675.042 B y
  103,83 s (63,4 s entre disparo y parada); su sha256 coincide con el manifest. Ensamblado a las 02:20:19 y cerrado
  a las 02:22:12. Batería: máximo leído de 41,6 °C.
- **TRANSCRIPCIÓN MALA, SIN RESOLVER:** idioma `es` (0,93) y 168 s de proceso, pero los segmentos 0-27 (de 0 a 56 s)
  repiten «¿Qué es el que me gusta?» 28 veces. El disparo cae hacia el segundo 40, así que puede haber sustituido
  unos 16 s de voz real: falta oír el vídeo y comparar. El resto tiene muchos errores. `status` es `complete`, sin
  aviso: es un texto que no se puede dar por bueno. Causa sin comprobar. El arreglo del idioma no lo evita. Nada
  programado: el modelo y el JSON necesitan acuerdo.
- **Copias en el PC, SIN CIFRAR, con permiso del usuario:** los dos vídeos (sha256 idénticos a los originales) y
  la transcripción de INC_000052 (`.json`, más un `.txt` legible) en `BodyCamBackups/prueba_2026-11-30/`. El
  usuario dice que los vídeos «se ven bien»; no ha dicho nada del sonido. Los símbolos que veía pueden deberse a
  abrir el `.fev`, que está cifrado (no ha dicho qué archivo abrió). **Hay que borrar también estas copias.**
- **Falta:** confirmar el sonido y qué se dice entre los segundos 40 y 56 de INC_000052, el permiso para investigar
  la transcripción con esas copias, borrar todo con su OK y restaurar upload.conf. **No borrarlos antes de decidir si hacen falta para el arreglo.**

## 2026-11-30 (4) — «No» para el vídeo y la transcripción: HECHO EN EL CÓDIGO, SIN INSTALAR

Contrato: `transcript-format.md` §6, bloque «Bodycam, "No"». Copiado a `docs/` (programado, sin instalar ni probar).

- **`NoSubir.kt`:** marca `no_subir` en la carpeta privada del incidente, solo en las paradas con pregunta. Se
  guarda antes de preguntar y de cerrar el incidente. Si no se puede guardar, ni se pregunta ni se cierra: se
  conserva todo y sale un aviso en pantalla. «No», los 30 s, otra grabación y un apagado no la tocan. Solo la
  quitan «Yes» y `UPLOAD_RESUME`; si no se puede quitar, no sale nada.
- **`UploadService`:** la mira al encolar, al reanudar y al atender cada pieza. **`ChunkedUploader`**, antes de
  cada intento y otra vez justo antes de cada PATCH. Un PATCH ya empezado no se corta.
  `uploadDecisions` y `assembledIncidents` desaparecen: decide la marca en disco.
- **Dos marcas:** `UPLOAD_CANCEL` no cambia y sigue sin frenar la transcripción. `UPLOAD_LIST` muestra las dos
  como canceladas. `UPLOAD_RESUME` y el comando por adb quitan ambas, o dan error y no encolan nada.
- **Transcripción:** se cifra en un `.tmp` y se renombra, para que un «Yes» a mitad no suba un `.fev` a medias.
- **TOKEN:** `processCommand` → `procesarToken` → `resumePending`. Con la marca no sale nada; sin ella, se
  encolan las dos piezas. BootReceiver, MainActivity y CierreIncidente llaman al mismo `resumePending`.
- **Tests:** 95 de 95 (18 nuevos). TOKEN y `UPLOAD_RESUME` pasan por el `processCommand` real, con el
  emparejamiento y el canal simulados. Se quitaron 14 protecciones una a una y siempre falló algún test; las
  fuentes quedaron idénticas. **Sin test:** la pantalla (pregunta, respuestas, 30 s, aviso), `Transcriber.run`
  entero (solo su llamada final y que un `.tmp` no cuenta), los tres componentes que llaman a `resumePending` (se
  prueba la función) y un apagado real. `IdiomaPorVoz` sigue sin mutaciones.
- **APK candidato, con la pregunta inmediata, el idioma y el «No»:**
  `BodyCamBackups\W1_app_1.4_candidata_2026-11-30_No.apk`, sha256
  `2f9412f105865a8df7a0cf3f3f3e878d64f8c5ad8269f722999f50c63272800d`, 74.033.650 B, certificado `d3cd018c…`.
  Recompilación forzada, sin fuentes posteriores y con las clases nuevas en el dex.
  **Error corregido:** en el primer intento Gradle no arrancó (por `MSYS_NO_PATHCONV=1`) y se copió el APK
  antiguo `050980cf` con ese nombre. Se borró esa copia; la de ahora es la buena.
- **Móvil** (lectura de su código, sin pruebas): no ha encontrado nada que reactive subidas solo ni que suba
  la copia Bluetooth. Con varias cámaras, un toque sobre la lista anterior puede afectar al mismo INC_xxx de
  esta unidad: lo decide el usuario en MOVIL. Que los comandos lleven la unidad está sin acordar ni programar.
- **Falta:** el permiso del usuario para instalar y probar en la W1. **La W1 sigue con `90187ba2` y las subidas
  activas:** con «No», la transcripción sube y el vídeo puede subir después. No grabar sin hablarlo antes.

- **Nexus ha revisado** (solo lectura) la huella, la firma y los 95 tests, además del código del «No», y no ha
  visto nada contra el §6. No ha revisado `IdiomaPorVoz`, los tests nuevos ni las mutaciones.
- **Plan de prueba revisado, SIN APROBAR por el usuario:** Bluetooth de los móviles apagado; pausar las subidas
  ANTES de instalar; dos grabaciones («No», con reinicio de la app, y «Yes»), una empezando a hablar pasados 30 s
  del vídeo, contando el pre-roll; `logcat -d` tras cada una; parar a 50 °C. Verlas y oírlas antes de borrarlas,
  con su OK. Con `enabled=false`, `resumePending()` sale antes de mirar la marca: la prueba NO demuestra que
  la marca frene la subida. Hacerlo con el servidor tus del PC sería otra prueba, con permiso aparte.

## 2026-11-30 (3) — INC_000050 borrado y SUBIDAS RESTAURADAS; decisiones del usuario

- **Borrado, aprobado por el usuario:** solo INC_000050, en las dos rutas. Comprobado justo después y 45 s más
  tarde: 0 rutas con ese id y 0 incidentes. Se borró sin reproducir el vídeo y sin tener el log de la unión.
  El contador sigue en 50.
- **upload.conf restaurado** solo después de esa comprobación (md5 `e548888768476e010429f3954dd7776d`, sin
  `enabled`). **Las subidas ya no están en pausa.** Los md5 de identity, ciclo y shared_prefs son los mismos
  antes y después de borrar, y las claves siguen en el Keystore.
- **«No» para el vídeo y la transcripción:** decidido sabiendo que cambia el contrato. Se acuerda con Nexus
  antes de programarlo.
- **Idioma:** no se fija el español; hay que mejorar la detección. El usuario no ha dado una lista de idiomas.
- Instalar, hacer una grabación larga y usar Agora siguen necesitando permiso.

### Detección del idioma: HECHA EN EL CÓDIGO, SIN INSTALAR NI MEDIR

- **`IdiomaPorVoz.kt`:** busca hasta 3 tramos de 30 s con más voz, sin solaparse, y combina las probabilidades
  de cada idioma según los segundos de voz. Si no encuentra voz, usa los primeros 30 s, como antes. La voz se
  estima por energía sobre el ruido de fondo: un ruido a golpes puede confundirla.
- JNI devuelve ahora la probabilidad de todos los idiomas. Transcriber espera entre pasadas si se está
  grabando (una ya empezada no se corta) y anota los tramos y el tiempo en el log. No se limita la lista de
  idiomas. No cambian el modelo ni los campos del JSON, pero `language_probability` pasa a ser la media ponderada.
- **Tests:** 77 de 77, 7 nuevos con audio inventado. Prueban qué tramos se eligen y cómo se combinan, **no si
  Whisper acierta el idioma**. Falta medir en la W1 el acierto, el tiempo y el calor. Aunque acierte el
  idioma, el modelo tiny puede seguir dando un texto malo. El vídeo sigue usando un solo idioma.
- **«No» para ambos:** propuesta de contrato enviada a Nexus, SIN PROGRAMAR. La marca se guardaría antes de
  preguntar, frenaría también la transcripción y se quitaría con «Yes» o con UPLOAD_RESUME. Falta decidir qué
  marca se usa: `upload.cancelled` cambiaría UPLOAD_CANCEL. También falta que el móvil confirme que no sube su
  copia de la transcripción y que permite reactivar la subida.

## 2026-11-30 (2) — Directo en local, sin Agora: LOS CUATRO PERFILES BIEN; SUBIDAS EN PAUSA

Fecha de la W1. App `90187ba2`, anillo armado, USB conectado, 45 s por perfil, sin grabar ni transcribir. La
batería empezó cada prueba entre 35,4 y 35,9 °C. Los arranques van separados unos 65-77 s.

| Perfil | Lecturas | MB/s | Media / p95 / máx (ms) | Mayor intervalo en evidencia | Batería °C (inicio/fin) |
|---|---|---|---|---|---|
| base (sin lectura) | - | - | - | 43,35 ms | 35,6 / 35,6 |
| 360 (12 fps) | 12,01 fps | 11,07 | 17,97 / 18,76 / 50,32 | 49,27 ms | 35,4 / 35,6 |
| 540 (12 fps) | 11,99 fps | 24,87 | 23,66 / 25,05 / 48,01 | 49,70 ms | 35,6 / 35,8 |
| 720_10 | 9,99 fps | 36,83 | 32,04 / 36,67 / 48,54 | 44,88 ms | 35,9 / 35,8 |
| 720 (12 fps) | 11,99 fps | 44,19 | 31,88 / 35,64 / 48,41 | 46,81 ms | 35,8 / 35,9 |

- **Evidencia:** en todos, 360 fotogramas por segmento, 24,00 fps y 0 huecos. Se analizaron dos segmentos por
  prueba (unos 30 de los 45 s), no todo el tramo.
- **720p a 12 fps:** la lectura mantiene los 12 fps y no se ve pérdida en la evidencia analizada.
- **NO mide** el codificador ni la red de Agora, lo que llega a Nexus, el calor de un directo largo ni grabar
  o transcribir a la vez. No se cambian el §6 ni el perfil por defecto (360) sin el OK del usuario.
- Logs: BodyCamBackups/prueba_2026-11-29/log_perfil_*.txt. INC_000050 y la pausa siguen igual.

### Transcripción y «No» (solo diagnóstico, sin programar)

- **El usuario habló en español** y salió `nn`. El idioma se detecta una sola vez con los primeros 30 s y se usa
  en todo el vídeo. Aquí el pre-roll ocupa unos 37 s: hipótesis, sin probar, de que en esa parte no hablaba. Con
  el modelo tiny, el texto es poco fiable: el principio sale en inglés y el resto, en español con errores.
- **El «No» al vídeo** solo está en memoria: `resumePending()` puede subirlo después. Se podría guardar con la
  marca de UploadCancel, que no borra nada y se puede retirar. Falta decidirlo.
- **La transcripción sube aunque se responda «No»:** Transcriber llama a `startTranscript()` sin mirar la
  respuesta, y `resumePending()` tampoco la frena. Es lo que se decidió el 2-oct («sube ya, se suba o no el
  vídeo»). Falta que el usuario decida si el «No» debe frenarla también.

- **CORRECCIÓN DEL «NO»:** no son fallos frente al contrato. transcript-format.md §6 (leído en aeria-contracts y
  en docs/) dice que la transcripción sube siempre y que, con «No», el vídeo sube más tarde («when the unit
  connects or the officer decides»). Que el «No» frene algo sería un cambio de contrato que afecta al móvil y a
  Nexus. **No programarlo hasta que el usuario lo decida sabiendo esto y se acuerde el contrato.**
- **La pregunta al parar también cambia el §6** (puntos 2 a 4 y el párrafo del tope, solo en la bodycam). El
  código se queda; **no instalarlo hasta acordar el texto.** La copia de docs/ no tiene el párrafo de Nexus del
  29-nov (la transcripción válida evita Video Indexer): hay que igualarla.
- **Idioma, propuesta sin programar ni medir:** detectar en los tramos con más voz, con una lista corta de
  idiomas elegida por el usuario. La confianza ya está en el JSON (`language_probability`), pero no sirve para
  descartar: aquí fue 0,79 y estaba mal. Nexus quiere resolver el uso de transcripciones malas antes de
  desplegar su cambio.

- **Contrato de la pregunta al parar: ESCRITO y revisado con el código** (transcript-format.md §6-§7,
  upload-protocol.md §6 y CHANGELOG). Cuadra. Dice «coded, not installed»: instalar necesita el OK del
  usuario. Copiado entero a docs/TRANSCRIPT-FORMAT.md. En docs/UPLOAD-PROTOCOL.md solo se actualiza la
  transcripción: hay otras diferencias antiguas con el contrato (recibo, metadatos, §5.1 a §5.3 y fotos) por revisar.
- **Aclaración del contrato, copiada a docs/:** empezar otra grabación con la pregunta abierta cuenta como «No»
  (ya era así). En el contrato también cambia el ejemplo de `incident_id`, que ahora lleva el prefijo.
- **Los 900 s de Nexus:** según sus cuentas, con una sola medida, se superarían con vídeos de unos 11 min, o
  menos si la transcripción se retrasa. Pasado ese plazo, el siguiente envío puede pagar Video Indexer. Medir
  una grabación larga y cambiar el plazo los decide el usuario.

## 2026-11-30 (1) — Grabación de prueba en la W1: UNIÓN Y CIERRE BIEN; SUBIDAS EN PAUSA

Fecha de la W1; en el PC seguía siendo 29-nov. Incidente de prueba: **INC_000050** (contador 50).

- **Unión:** un solo mp4 de 72.035.579 B y 89,6 s (52,2 s desde el disparo hasta la parada; el resto es
  pre-roll). Vídeo: 2.150 muestras, 23,99 fps, hueco máximo de 55,2 ms. Audio: 4.196 muestras, hueco máximo
  de 46,5 ms. Las cajas mp4 cuadran y no hay `segmentos/` ni `assembling.tmp`. Los SHA-256 del claro y del
  .fev son los del manifest. Se leyó en memoria, sin copiar el vídeo al PC. **No se ha visto reproducido.**
- **Cierre:** `ensamblado` observado y `cerrado` a las 00:32:13. Proxy 1264x720 a 15 fps en 96,6 s.
- **Log perdido:** falta el de la unión, porque el registro continuo se cortó antes. `Muestras(...)` no se
  ha visto. Que coincidan se deduce del código (si no, queda `fallido`), no del log.
- **Subidas:** .uploads.json vacío. A las 00:34:14, la pausa retuvo la transcripción («sin subida por
  bloques configurada»). Del tramo sin log no se puede afirmar lo mismo con el registro.
- **Transcripción:** `complete`, 4 segmentos, cifrada a las 00:34:14. Detecta el idioma `nn` (noruego
  nynorsk), con 0,79: **hay que revisarlo** si se habló en español. No se ha leído el texto.
- **Batería:** de 27,2 °C antes de grabar a 44,1 °C a las 00:35. La prueba del directo espera a que baje.
- **NO se borra INC_000050 ni se restaura upload.conf de momento.**
- **Pedido por el usuario:** la pregunta de subida tiene que salir nada más parar. Ahora espera hasta 90 s a
  la transcripción (decisión del 2-oct); aquí agotó los 90 s y la transcripción acabó casi 4 min después
  de parar. **HECHO EN EL CÓDIGO, SIN INSTALAR:** al parar sale directamente «Send to the server?»
  (`showUploadPrompt`). Se quitan la pantalla «Transcribing…», su espera y lo que solo usaba ella en
  RecordingActivity, RecordingOverlay y Transcriber. La transcripción sigue en segundo plano. Compila y
  pasan los 70 tests, pero no cubren esta pantalla. No se ha generado un APK con este cambio: la W1 sigue
  con `90187ba2`, que tiene la espera de 90 s. Falta probarlo en la W1.

## 2026-11-29 (8) — Prueba en la W1: INSTALADA Y CON LAS SUBIDAS EN PAUSA, falta grabar

- **La instaló el usuario con Android Studio** a las 23:24:57 (hora de la W1) y confirmó que el Bluetooth
  está apagado. Se instaló antes de poner la pausa, pero no había incidentes.
- **APK instalada:** 73.019.603 B, sha256 `90187ba2…159cde` (la de build/intermediates/apk/debug), firma
  `d3cd018c…`. Respecto a `bb6f69a3` solo cambia AndroidManifest.xml (la app instalada tiene la marca
  TEST_ONLY; no se han comparado los manifest campo a campo) y falta
  lib/armeabi-v7a/libwhisper_jni.so. La W1 usa arm64-v8a y tiene la suya. Fuentes iguales a las probadas.
- **Datos conservados:** firstInstallTime sigue siendo del 22-nov, BWC-7D6F, contador 49 y 0 incidentes.
  El Keystore tiene `aeria.bwc.key` (clave, certificado y CA) y `falcon_evidence_v1`, listados con
  `keystore_cli_v2 list`. **No se ha probado a firmar ni se ha validado el certificado.** No se usó `bwc_cert`
  (reinstala el certificado) ni `bwc_enroll` (crea una clave si falta). No había md5 por archivo de antes
  de instalar; los de identity tienen fecha del 23-nov y el de ciclo, del 22-nov.
- **PAUSA PUESTA:** upload.conf solo añade `enabled=false` (md5 `66cd06c8…7f00`). El original
  (`e548888768476e010429f3954dd7776d`) está en BodyCamBackups/upload.conf.W1_original_2026-11-29.
  **No restaurarlo hasta borrar la grabación de prueba y comprobar las dos rutas.**
- **El registro continuo del log se cortó:** Claude Code lo paró por falta de memoria en el PC. No se vuelve
  a iniciar sin que lo pida el usuario. Lo guardado hasta entonces está en
  BodyCamBackups/prueba_2026-11-29/log_prueba.txt. Tras grabar, sacar enseguida el log con `logcat -d`:
  el buffer de la W1 es limitado y puede haber perdido lo más antiguo.
- **Siguiente:** el usuario graba más de 30 s y para con el botón; se revisan la unión y el cierre, y después
  los perfiles sin Agora.

## 2026-11-29 (7) — Segmentos retenidos y cierres interrumpidos: HECHO Y PROBADO EN EL PC, SIN INSTALAR

El usuario eligió aquí la opción 1: arreglar estos dos riesgos y después hacer la prueba en la W1.
Resuelve dos límites de la entrada 6. **Aún no se ha instalado ni se ha tocado la W1 (solo lecturas).**

- **`SegmentosRetenidos.kt`:** un segmento que no se puede mover a su incidente queda fuera del anillo.
  No lo borran `trimRing()` ni `clearRing()`, y no entra en otro incidente. La marca va en
  files/segmentos_retenidos; si no se puede escribir, solo protege hasta que la app se reinicie. El
  incidente queda `fallido`, y el segmento hay que recuperarlo a mano.
- **`CierreIncidente.kt`:** los pasos del cierre salen de RecordingActivity. `reanudar()` (MainActivity
  y BootReceiver) termina los que quedaron en `ensamblado`, con las horas de la marca: cifrado, proxy y
  manifest. Comprueba el vídeo, espera a que no se esté grabando para empezar y no repite un cierre que
  ya esté en marcha. El primer intento lleva proxy y los tres siguientes no, por si el proxy tumba la
  app. Después se deja sin borrar nada. Si faltaba la transcripción, la encola. Los `abierto` NO se
  reanudan: les pueden faltar trozos.
- **Tests:** 70 de 70 (CierreTest, 10, y 4 más en EstadoIncidenteTest). Seis protecciones nuevas
  quitadas una a una: siempre falló algún test; fuentes restauradas (md5). La primera pasada no llegó a
  ejecutarse por un error de comillas en el script. En los tests el cifrado y el proxy fallan siempre
  (no hay Keystore ni códecs), y el cierre tiene que terminar igualmente: no prueban esos dos pasos.
- **APK candidata:** 74.371.046 B, sha256 `bb6f69a3…bc7b62`, misma firma que la app de la W1 (CORREGIDO: al
  recompilar cambia el sha256; ver la nota del final). Copia en BodyCamBackups/W1_app_1.4_candidata_2026-11-29.apk. Sustituye a la
  `40bd6140`.
- **W1 antes de instalar (23:14, hora de la W1):** 0 incidentes, contador 49, cámara cerrada, solo
  BtServerService, batería 100 % y 23,4 °C, upload.conf con md5 `e548888768476e010429f3954dd7776d`.
  Queda en buffer/ un SEG_ suelto de las 20:27: se borrará al armar, como siempre.
- **Siguiente:** que el usuario confirme que el Bluetooth de los móviles emparejados está apagado.
  Después, repetir las comprobaciones, pausar las subidas e instalar con `-r`. Agora sigue sin autorizar.

- **CORRECCIÓN (pregunta de aeria-nexus):** la recompilación tras restaurar las fuentes no rehízo el APK:
  Gradle recompiló el Kotlin y dejó dex y empaquetado en UP-TO-DATE. Al forzar Kotlin, dex y empaquetado
  (20:17:55) sale otro fichero: 74.029.834 B, sha256 `050980cf…dd4431a`. Sus 166 archivos internos (dex,
  .so, recursos…) son los mismos que en `bb6f69a3`, comparados por SHA-256: cambia el fichero APK, no su
  contenido. `bb6f69a3` está en BodyCamBackups y `050980cf` en app/build. Falta que el usuario decida cuál
  se instala; se propone `bb6f69a3`, desde la copia.
- **Riesgo que ya existía, sin tocar:** el «No» a la subida solo se guarda en memoria (`uploadDecisions`).
  Nada lo guarda en disco, y `resumePending()` puede subir después ese incidente. En la prueba lo evita
  `enabled=false`, no responder «No». Cambiarlo es decisión del usuario.

## 2026-11-29 (6) — Subida parcial, token por destino y unión segura: HECHO Y PROBADO EN EL PC, SIN INSTALAR

El usuario aprobó en esta sesión programar y probar (a), (b) e IncidentAssembler, y acordar el contrato
con aeria-nexus antes de exigir el mismo origen. **No se ha instalado nada ni se ha usado Agora.**

- **(a) `EstadoIncidente.kt`:** marca privada `cierre.json` (abierto → ensamblado → cerrado, o fallido).
  Vídeo, manifest, proxy, copia al PC y borrado del claro exigen `cerrado`; la transcripción sale desde
  `ensamblado`. Un incidente sin marca solo sale si manifest y disco cuadran. Los nuevos llevan
  `control_cierre` en officer.json para no pasar por antiguos. `UploadService` lo mira al reanudar y al
  subir, antes de cifrar, conectar o escribir el recibo. `payloadOf` ya no coge el primero de varios.
- **(b) `SeleccionToken.kt`:** el token de pruebas solo vale en debug y hacia `http://` con IP local;
  también en SosNotifier. Cada intento de ChunkedUploader usa una sola credencial. Sin credencial no se
  cifra ni cambia el recibo. `esLocal` daba por local `http://192.168.1.4:x@otro.com/`: corregido.
- **Mismo origen:** contrato cambiado por aeria-nexus (upload-protocol.md §3.1, comprobado en disco);
  docs/UPLOAD-PROTOCOL.md actualizado. Se comprueban la Location, la sesión guardada y, en `open()`,
  todas las peticiones. Un /status de otro origen no cuenta como entrega. `session_url` solo se escribe
  en los recibos, nunca se lee. `api_url` queda fuera de la regla.
- **IncidentAssembler + `PublicarUnido.kt`:** las piezas se apartan en `segmentos/` y solo se borran con
  el vídeo en su nombre definitivo y comprobado: tantas muestras de vídeo y audio como se escribieron.
  No pisa un `assembling.tmp` que ya exista. Si ya consta un fallo, no une nada.
- **Ojo:** GrabadorEvidencia (sin tocar) borra un segmento vacío y avisa igual de que está sellado. Que
  falte el fichero no es un fallo; que exista y no se pueda mover, sí.
- **PC:** el índice pasa a formato 2 y solo lleva incidentes cerrados. AeriaDescarga exige ese formato,
  con hash y rutas válidas, y copia solo lo que está en él. Tras 45 s acepta un índice anterior: no se
  exige que sea reciente (cambia lo propuesto), porque con el reloj mal no copiaría nunca. Un .exe
  antiguo sigue copiándolo todo.
- **Tests (los primeros del repo):** `./gradlew :app:testDebugUnitTest`, 56 de 56: 21 de estado, 10 de
  unión, 9 de token y 16 con el UploadService y el ChunkedUploader reales (Robolectric) contra
  127.0.0.1. Al quitar 7 protecciones, una a una, siempre falló algún test; fuentes restauradas (md5).
  JUnit y Robolectric son solo para los tests: no van en el APK.
- **APK de debug** (con los perfiles 360, 540, 720_10 y 720; 360 por defecto): 74.367.177 B, sha256
  `40bd6140…bcbecf`, misma firma que la app de la W1. Release: solo se ha compilado el Kotlin.
- **SIN PROBAR:** MediaExtractor/MediaMuxer reales (el recuento de muestras es lo primero que hay que
  mirar en la W1: si difiere en un vídeo bueno, lo retendrá), RecordingActivity, SosNotifier, el índice
  de DescargaPc en una unidad, Keystore, sello, cifrado, HTTPS real y AeriaDescarga (solo compilado:
  Smart App Control lo bloquea). El filtro de EvidenceRetention y la selección de `payloadOf` tampoco
  tienen test propio. No hay emulador creado, y el APK solo lleva librerías ARM.
- **LÍMITES:** si la unidad se apaga entre `ensamblado` y `cerrado` (el proxy tarda más o menos lo que
  dura el vídeo), el incidente queda retenido y nada reanuda el cierre: solo puede salir la
  transcripción. Los retenidos solo se ven en el log, no en el móvil. FileServerService sigue
  sirviendo los .mp4 por HTTP. Si el grabador avisa de un fallo al grabar, se retiene el incidente
  entero. Si al parar no se puede mover un segmento, se queda en `buffer/`, y `clearRing()` lo puede
  borrar al rearmar o desarmar: ya pasaba antes y no se ha tocado.

## 2026-11-29 (5) — Incidentes de la W1 borrados por aeria-nexus; comprobado aquí

Cierra la entrada 4. Lo hizo aeria-nexus, que dice que el usuario lo confirmó allí («Borrar todo, son
pruebas»): 45 incidentes, sus datos privados y la foto IMG_20260929_234023 con su `.fev`, sin copia.

- **Visto por nosotros a las 21:44 (hora de la W1), solo leyendo:** 0 carpetas INC_ en las dos
  rutas, 0 `.fev`, `.incident_seq` = 49, 2,0 GB usados. La app sigue en el PID 1459 (no se ha
  reiniciado), la cámara está cerrada y solo está activo BtServerService. Siguen ahí `upload.conf` y
  los archivos de identity, ciclo y shared_prefs, sin fecha de modificación posterior al borrado.
- **Dicho por aeria-nexus, no repetido aquí:** mismo md5 antes y después en esos archivos. Nadie ha
  probado la clave del Keystore ni el certificado: hay que hacerlo antes de dar la identidad por buena.
- INC_000049 ya no bloquea la instalación, ni hay que esperar al hash de los 79 `.fev`. Se puede
  volver a usar adb en modo lectura.
- **El fallo de la subida parcial sigue en el código** y puede repetirse con otro incidente sin cerrar.
  Faltan el OK del usuario en esta sesión para el arreglo, para exigir el mismo origen en el token
  (cambia el contrato), para instalar y para Agora.

## 2026-11-29 (4) — AVISO de aeria-nexus: va a borrar los incidentes de la W1 (sin confirmar)

- Según aeria-nexus, el usuario eligió allí «Borrar todo, son pruebas»: los 45 incidentes
  (INC_000004 a INC_000049) y la foto IMG_20260929_234023, con sus datos privados y sin copia. Lo hace
  esa sesión. En esta no hemos borrado nada, y el usuario no lo ha confirmado aquí.
- Dice que conserva la app, la identidad y el certificado BWC-7D6F, upload.conf y .incident_seq.
- **No usar adb con la W1 hasta que aeria-nexus avise de que ha terminado.** Si se confirma el
  borrado, ya no hará falta marcar 049 ni recuperar sus segmentos.
- El fallo de la subida parcial sigue en el código. Siguen sin autorizar el arreglo, instalar y Agora.

## 2026-11-29 (3) — INC_000049: revisión y diseño del arreglo, SIN PROGRAMAR

Encargo de aeria-nexus. Solo lectura. Falta el OK del usuario para el arreglo y para instalar.

- **Token:** en debug, sin token prestado ni `token=` en upload.conf, `UploadConfig.token()` da
  `stub-token` también para Nexus. `rechazar()` no hace nada si el token no es el prestado, así
  que no bloquea los reintentos. Encaja con el 401, pero no se ha visto qué token se envió.
- **Intentos:** el `.fev` parcial existe (12.117.578 B, 20:27:09). La carpeta se modificó a las
  20:14:38, justo tras arrancar la app. Encaja con dos cifrados (20:14 y 20:27), sin demostrar.
  Sin manifest, `payloadOf` vuelve a cifrar en cada intento, con otra clave y otro hash. No se
  sabe qué lanzó el de las 20:27. Corrección: el log `main` empezaba a las 20:39 en la revisión;
  las 20:14 eran del log `system`.
- **Los 45 incidentes:** 42 tienen `upload.cancelled`; 047 y 048 están entregados en Nexus; **049
  es el único sin entregar y sin marca**. 035 y 037: 2 mp4 sin manifest. 036: 3 mp4, uno de 0
  bytes, con manifest (tener manifest no garantiza que esté unido). 007: 1 mp4 sin manifest,
  entregado al stub local. El manifest de 042 existe, pero el script no lo pudo leer.
- **Otras salidas:** `DescargaPc` publicaría el `.fev` parcial. Además, `AeriaDescarga` copia los
  `.fev` que no estén en el índice, o todos si no hay índice: filtrar solo la unidad no basta.
  La transcripción se sube sin mirar si hay cierre. Para 049 no hay ninguna. El manifest y el
  proxy también salen solos en un caso como el de 036.
- **Arranque:** `install -r` mata el proceso viejo. No hay receptor de MY_PACKAGE_REPLACED. Al abrir
  MainActivity: upload_resume del intent, si lo hay, y después `resumePending`. El BootReceiver
  también la llama. Un token nuevo o UPLOAD_RESUME también lanzan subidas.
- **Diseño:** estado privado `abierto` → `ensamblado` → `cerrado` (o `fallido`), una decisión pura
  en `EstadoIncidente` aplicada en todas las salidas ANTES de cifrar o escribir el recibo, y
  para lo antiguo un manifest con parada, 1 segmento y el mismo fichero y tamaño. El token se
  elige según el destino y es el mismo en toda la petición. El stub solo vale para `http://` local.
- **Riesgo aparte del token:** `ChunkedUploader.open` manda el token a la `Location` o a la sesión
  tus guardada (hasta 7 días) sin comprobar que sea el mismo origen que `base_url`.
- **Otro riesgo:** `IncidentAssembler` borra los segmentos antes de renombrar `assembling.tmp`. Si
  se corta ahí, el vídeo completo queda solo en el `.tmp`. Ahora no hay ninguno en la W1.
- **Mitigación posible, sin aprobar:** crear `upload.cancelled` en 049. La build actual ya la
  respeta, pero UPLOAD_RESUME la quita. No usar `am start`: podría abrir la app.

## 2026-11-29 (2) — Build de prueba del directo lista, SIN INSTALAR; INC_000049 a medio cerrar

- **Hallazgo grave, anterior a esta prueba: `INC_000049`** (W1, solo lectura):
  - tiene 12 segmentos del 24-nov (unas 12 x 12 MB) sin unir y sin `manifest.json.fev`: no llegó
    a cerrarse. La causa no se conoce (CORREGIDO en la entrada 3: el log de la app no llega ni a las 20:27);
  - `UploadService.payloadOf`, sin manifest con `crypto`, coge `incidentSegments().firstOrNull()`:
    el 29-nov a las 20:27 cifró e intentó subir SOLO el primer segmento. Nexus contestó 401
    `token_invalid` («Not enough segments»: habla del token, no del vídeo). `delivered=false`;
  - si un intento así se acepta, el incidente entero queda como entregado y el resto no se sube;
  - los 12 `.mp4` siguen en la W1 y `DELETE_PLAINTEXT=false`. Con `true`, un recibo válido del
    primer segmento borraría los 12. **No activarlo antes de arreglar esto.**
  - Nada en el código recupera un incidente a medias. Cada arranque o token nuevo reintenta la
    subida. Por eso NO se ha instalado la build. Falta la decisión del usuario.
- **Build de debug (compilada, sin instalar ni probar):** `PruebaDirecto.kt` (nuevo) y cambios en
  `VistaPreviaGl`, `DirectoSupervision`, `RecordingActivity` (solo cómo crea la vista previa) y
  `BtServerService` (registro en debug). No cambian `GrabadorEvidencia` ni el flujo bajo.
  - Perfiles: 360 (por defecto, como siempre), 540 (12 fps, 900 kbps), 720 (12, 1500) y 720_10
    (10, 1300). En memoria; caducan a los 15 min o al reiniciar. El directo fija el suyo al empezar.
    OJO: con un perfil elegido, el próximo directo real, pedido desde Nexus, también lo usa.
  - En release el perfil siempre es 360 y no se registran los receptores.
  - `DIRECTO_LOCAL` mide dibujar + glReadPixels + copia sin Agora (tope 60 s; pide anillo armado;
    para con incidente, SOS, PTT, directo o batería a 50 °C) y los huecos de cada segmento cerrado
    que le dé tiempo a leer. `base` es la referencia sin lecturas. No mide el codificador de Agora
    ni los huecos entre segmentos.
  - `onLocalVideoStats` saca en debug todas las muestras con los datos de adaptación.
- **Corrección de cálculos:** con la cámara a 25 fps, el límite de 12 da 12,5 fps y uno de 10 daría
  8,3; `720_10` reparte por calendario. 720p a 12,5 fps suma 250.920 bloques/s; a 10 fps, 241.920.
  El codificador declara 245.760; no se sabe si se reparte.
- **Compilación:** `assembleDebug` y `compileReleaseKotlin` bien. `testDebugUnitTest` da NO-SOURCE:
  **el repo no tiene tests**, así que «pasan los tests unitarios» (22-nov) no prueba nada.
- **W1 (30393016471440), solo lectura:** cámara cerrada, anillo sin armar. El certificado de firma
  de la APK instalada coincide con el de la APK nueva (d3cd018c…58a4), comprobado con apksigner.
  Copia de la instalada en `BodyCamBackups/W1_app_1.4_instalada_2026-11-23.apk` (carpeta del usuario).
- **La build lleva también `DescargaPc`, sin probar.** Con USB calcula al arrancar el hash de los
  79 `.fev`. Antes de medir hay que esperar a «índice publicado».

## 2026-11-29 — Revisión: por qué el directo se ve mal en Nexus (sin cambios de código)

Encargo de la sesión aeria-nexus. W1 **no conectada** (adb solo ve el Samsung A56): el punto 2
(lo que emite de verdad hoy) queda sin medir. No se ha tocado código, contrato ni aparatos.

- **Causa en el código:** el límite es nuestro. La cámara entrega la vista previa a 1280x720 y
  `VistaPreviaGl` la reduce a 640x360 antes de Agora. `DirectoSupervision`: alto 640x360, entran
  12 fps (codificador a 15) y 500 kbps; bajo 320x180, 8 fps y 150 kbps. Ampliar en el panel no
  recupera detalle. El panel pide el bajo con 2 o más casillas. No se sabe qué flujo veía el usuario.
- **Otros factores:** sin `degradationPreference`; en el SDK 4.3.0 el constructor usa
  `MAINTAIN_QUALITY` (bytecode), que según la documentación 3.x baja antes los fps. Giro = sensor+90
  (180 si el sensor da 90, según los comentarios): no debería salir vertical, sin verificar.
- **Ya medido (sonda del 22-nov, 60 muestras):** ancho 640 en todas, 10,6 fps y 321 kbps de media
  (255-453, con 450 pedidos), por hardware. Se empujaban 12,5/s y salían 10,6. OJO: la sonda usaba
  MediaRecorder y NO tenía flujo bajo. Con la configuración real solo hay 40 s (12 fps, 492 kbps).
- **Cálculo (no medido):** RGBA leído a 12 fps: 11 MB/s a 360p, 25 a 540p, 44 a 720p. Macrobloques/s
  con 1080p25 más el flujo bajo: 217k, 230k y 249k. Unisoc anuncia codificación 1080p30 (245k): 720p
  quedaría justo por encima, si ese fuera el tope conjunto. Falta confirmarlo en la W1.
- **Riesgo principal:** si la GPU tarda en soltar la vista previa, podría frenar también a la
  cámara y al grabador. Hay que medir la evidencia, no solo el directo.
- **Propuesta:** 960x540 a 12 fps y ~900 kbps como primer candidato; 1280x720 a 12 fps y ~1500 kbps
  solo si pasa la prueba. El flujo bajo no cambia. Para medir hace falta una build de debug con
  tamaño y bitrate temporales y más estadísticas (la línea de `onLocalVideoStats` solo sale si
  coincide `ticks % 50`). **Pendiente de que el usuario la apruebe**, y también el cambio de contrato.
- **Agora:** cobra por la suma de resoluciones que recibe cada espectador (HD 3,99 $ y Full HD
  8,99 $ por 1.000 min, precio de lista). No se ha confirmado el umbral exacto del RTC.

## 2026-11-27 — Descarga automática al PC (AeriaDescarga.exe) — sin probar

Pedido del cliente: al enchufar la bodycam a un ordenador, que copie los vídeos a un disco
externo. La unidad no puede ver ni escribir los discos del PC (por USB el anfitrión es el
PC), así que el usuario eligió la opción del **programa de Windows**.

- **Unidad, `DescargaPc.kt` (nuevo):** al llegar `USB_STATE` conectado (receptor registrado en
  `BtServerService`), escribe `FalconOne/descarga_pc.json`: formato 1, BWC, `generado_ms` y
  cada `.fev` (menos `buffer/`) con ruta, bytes y SHA-256. Hash en caché por tamaño+fecha
  (`filesDir/descarga_pc_cache.json`). Escritura atómica (tmp + rename) y `scanFile` por si
  el MTP tirase de MediaStore. Solo `.fev`: el claro de EVD-007 no se ofrece.
- **PC, `tools/descarga-pc/AeriaDescarga.cs` + `build.cmd`:** WinForms en la bandeja, C# 5
  compilado con el csc de .NET Framework 4 (no hay que instalar nada). Detecta aparatos MTP
  con `FalconOne/` en "Este equipo" (Shell.Application), espera hasta 45 s al índice nuevo,
  copia cada `.fev` a `<disco>\Evidencias Bodycam\<BWC>\<ruta>` pasando por `.parcial\` y
  solo lo da por bueno si el SHA-256 coincide. `registro_descargas.csv` en el destino
  (fecha, equipo, usuario, BWC, ruta, bytes, hash, resultado). Lo que no está en el índice
  se copia comprobando solo el tamaño. Un `manifest.json.fev` que cambia guarda el anterior
  como `.anterior`. No borra nada de la unidad.
- **Disco:** se recuerda por número de serie de volumen, no por letra
  (`%APPDATA%\AeriaDescarga\config.json`). Primera vez → «¿Dónde quieres que se guarden los
  archivos al conectar la bodycam?». Si no está → pregunta otra vez. Menú: Descargar ahora,
  Cambiar disco de destino, Abrir carpeta, Iniciar con Windows (se activa sola la primera vez), Salir.
- **Compila:** el .exe sí. **No se ha podido ejecutar en este PC:** Smart App Control está
  activo y bloquea cualquier .exe sin firmar. En las comisarías pasará lo mismo → hace falta
  un certificado de firma de código. No se ha intentado saltar la directiva.
- **Sin probar en la W1** (no estaba conectada). Dudas que solo resuelve el aparato:
  1) si al enchufarla sale en modo «solo carga» y no en MTP (en kiosco nadie puede tocar la
  notificación); 2) que el MTP de Android 9 enseñe los `.fev` recién escritos; 3) que
  `USB_STATE` llegue a la app con targetSdk 28.
- **Riesgo ya existente que deja a la vista:** por MTP se ven también los `.mp4` en claro que
  la unidad conserva hasta el recibo (EVD-007). El programa no los copia, pero cualquiera con
  el explorador de Windows sí puede.
- Próximo: firma del .exe (o probarlo en un PC sin Smart App Control), probar con la W1.

## 2026-11-22 (noche, 3) — BWC-7D6F dada de alta en producción

- El usuario permitió reenrolar en el panel. `tools/alta-bodycam-iam.sh --url https://nexus.aeriaone.com
  --forzar` dio éxito y la W1 instaló el certificado con prueba de posesión correcta.
- Certificado: CN=BWC-7D6F, emisor AeriaOne Device Identity CA, serial 56c42ef5…cd53, válido hasta
  22-nov-2027. Misma clave que antes. Respuesta guardada en `tools/altas-iam/respuestas/`.
- Próximo: emparejar el Redmi; probar el directo cifrado y la subida.

## 2026-11-22 (noche, 2) — El teléfono veía un certificado «no emitido por AeriaOne»

- Síntoma (logcat del Redmi): `ENLACE NO FIABLE: El certificado de la bodycam no lo emitio
  AeriaOne`. Antes decía «no está dada de alta».
- Causa: la W1 no tiene certificado emitido (falló el paso 3 del alta), pero el alta sí creó
  su par de claves, y el Keystore pone junto a la clave un autofirmado de relleno.
  `Emparejamiento` solo comprobaba que hubiera certificado y mandaba ese en AUTH_ID.
- Arreglo: `Emparejamiento.kt` contesta «no dada de alta» si el certificado es autofirmado.
  Instalado con `-r`; no probado aún con el teléfono.
- Anclas de la W1 = producción (`issuing.device` 65a5d771…4b9d, `issuing.user` 75f75e97…cfee).
- SHA-256 SPKI del CSR actual: 8a51e696…63d8. El backend no puede devolver el certificado ya
  emitido: hay que reenrolar (el usuario pulsa «Allow re-enrollment» en BWC-7D6F; el backend
  avisa y entonces se repite `tools/alta-bodycam-iam.sh --forzar`, que reutiliza la clave).

## 2026-11-22 (noche) — Fases 1 y 2 PROBADAS en la W1; alta en producción a medias

Instalado con `adb install -r` (nunca desinstalar: borra la clave del Keystore y obliga a
reenrolar; así se perdió la identidad el 22-nov a las 00:31).

- **Grabador nuevo, medido:**
  - segmentos de 15,00 s con vídeo 1920x1088 a 24 fps y AAC 48 kHz de 14,99 s, los dos
    desde t=0;
  - sin huecos entre segmentos (los nombres distan 14,99 y 15,01 s);
  - incidente INC_000047: un único MP4 de 57,34 s de vídeo y 57,31 s de audio, del pre-roll
    a la parada (comprobado con el manifiesto), cifrado .fev, proxy y transcripción en marcha;
  - parar: 103 ms el grabador y 313 ms la captura entera; rearmado en menos de 1 s.
- **Directo, medido** (disparador de debug, canal `live_p1`, 40 s):
  - LIVE_OK en 406 ms; 12 fps, 492 kbps, 640x360;
  - 464 fotogramas y 1982 bloques de audio, ningún rechazo;
  - el anillo siguió rotando durante todo el directo (Agora no cogió la cámara);
  - acabó solo con `LIVE_ENDED:p1:timeout`.
  - Sin cifrar: la W1 no tiene la clave semanal porque perdió el emparejamiento.
  - **Sin comprobar la orientación:** el primer fotograma muestra una pared.
- **Alta en producción** con `tools/alta-bodycam-iam.sh --url https://nexus.aeriaone.com`:
  - el backend emitió el certificado de **BWC-7D6F**, pero la W1 no lo instaló: con la app
    viva, el intent se queda en cola detrás de RecordingActivity;
  - el script borraba su temporal y el certificado se perdió;
  - script corregido: force-stop antes del paso 3 y copia de la respuesta en
    `tools/altas-iam/respuestas/`;
  - pedido al backend que libere BWC-7D6F para repetir el alta.

## 2026-11-22 (tarde) — Fase 2: MediaRecorder sustituido por un grabador propio con un solo AudioRecord

Compila y pasan los tests unitarios. **Sin probar en la W1**: toca el núcleo de la evidencia y
hay que validarlo en el aparato antes de nada.

- **`GrabadorEvidencia` (nuevo)** sustituye a MediaRecorder en `RecordingActivity`:
  - vídeo H.264 por MediaCodec con superficie de entrada, con el mismo perfil (1080p a 8 Mbps)
    y la misma orientación;
  - AAC 48 kHz mono a 64 kbps desde un AudioRecord MIC (antes, AAC por defecto de
    MediaRecorder);
  - MediaMuxer por segmento.
- **Rotación:** por tiempo (≥15 s) en el primer fotograma clave, con un clave por segundo.
  El audio se reparte por marca de tiempo: lo anterior al clave se queda en el segmento viejo.
  Las mismas señales que MediaRecorder:
  - `alAbrir` pone `pendingNext` ANTES de crear el fichero;
  - `alSellar` lleva al hilo principal el antiguo NEXT_OUTPUT_FILE_STARTED;
  - `parar()` bloquea hasta cerrar el último segmento, como `stop()`.
  Anillo, pre-roll, promoción y ensamblado no cambian. Los segmentos se nombran con la hora
  real del corte.
- **Relojes:** el audio se pone en el reloj de la cámara (`SENSOR_INFO_TIMESTAMP_SOURCE`) y se
  cuenta por muestras, reanclando si se desvía más de 100 ms.
- **`MicrofonoCompartido` (nuevo):** el PCM que lee el grabador se reparte a oyentes. El
  directo publica con createCustomAudioTrack + pushExternalAudioFrame: Agora ya no abre el
  micro y el directo sale CON audio también grabando.
- **Sigue igual:** el PTT todavía corta el anillo para llevarse el micro (pasarlo al micro
  compartido es la fase 2b, por hacer). Con el PTT abierto, el directo pierde la imagen y el
  audio hasta que el anillo vuelve.
- **Probar en la W1:**
  1. el anillo rota cada ~15 s y los segmentos se reproducen;
  2. un incidente con pre-roll se ensambla en un único MP4, con audio en sincronía;
  3. Whisper transcribe ese audio;
  4. el directo de prueba da LIVE_OK, fps y audio empujado; revisar
     `primer_fotograma.png`;
  5. Agora no abre la cámara con `enableVideo`.

## 2026-11-22 — Directo de supervisión en la W1, fase 1 (imagen): programado, sin probar en aparato

El usuario aprobó (AskUserQuestion) la parte W1 del directo **y además** la reconstrucción del
audio con un AudioRecord único (fase 2). El backend y el panel ya estaban hechos.

- **`VistaPreviaGl` (nuevo):** la vista previa de `RecordingActivity` pasa ahora por la GPU:
  cámara → SurfaceTexture OES → pantalla (EGL sobre la superficie del TextureView) y, solo con
  un directo publicando, FBO 640x360 → glReadPixels a 12 fps. La cámara sigue con sus DOS
  streams (grabador + vista previa), el combo medido por la sonda. Si la GPU falla, se vuelve
  al camino directo de antes y el directo contesta `camera_busy`. La evidencia no cambia.
- **`DirectoSupervision` (nuevo):**
  - LIVE_START/LIVE_STOP; renovación por request_id; tope de 900 s desde el primer
    LIVE_START.
  - joinChannelEx en `live_<id>` con el uid de la W1, pista propia (createCustomVideoTrack +
    pushExternalVideoFrameById) y flujo pequeño 320x180 con setDualStreamModeEx.
  - Corta con timeout, con batería ≥50 °C, con >30 s sin red o con SOS (`cortarPorSos`, que se
    llama antes de que el SOS se lleve la cámara).
  - Destello azul del LED (200 ms cada 2 s, en `LedSignals`) y tonos `PttTones.directoEmpieza`
    y `directoTermina`.
  - Por ahora sin audio.
  - Debug: broadcast `DIRECTO_PRUEBA` y volcado del primer fotograma en
    `files/directo/primer_fotograma.png`.
- **Hallazgo para el contrato:** el SDK 4.3.0 NO tiene `enableEncryptionEx`. Se confía en que la
  clave puesta en el motor valga para la conexión Ex; a confirmar con el panel. Avisado al backend.
- No toca `isStreaming`: en el teléfono eso es SOS (lo pidió la sesión del teléfono).
- **Próximo:** probar en la W1 (no estaba conectada: solo el Redmi), comprobar la orientación
  con el volcado y que Agora no abra la cámara con `enableVideo`. Después, la fase 2 del audio.

## 2026-11-21 (noche) — W1 actualizada a dev_cifrado; sonda del directo: el HAL no da YUV junto al vídeo

- **Instalación** (con OK del usuario): la app vieja estaba firmada con la clave de debug del
  PC anterior y hubo que desinstalarla. Se perdieron la clave del Keystore, el emparejamiento BT
  y el alta; la sdcard se conserva. La APK vieja está guardada en
  `C:\Users\lilia\BodyCamBackups\W1_app_1.4_2026-09-30.apk`. El versionName sigue en 1.4: no se
  ha subido nunca.
- **`upload.conf`** sigue en `http://192.168.0.14:1080` (en debug, http a una IP privada se
  permite) y el bucle de reintentos continúa. Hace falta la URL https del backend.
- **Sonda, el HAL de Unisoc** rechaza vídeo + YUV hacia la CPU: «HAL not support video stream
  and callback stream simultaneously» (con 3 superficies y con 2). Ese camino queda descartado.
- **Sonda, modo GL** (`SondaDirectoGl.kt`): la vista previa 1280x720 entra en un SurfaceTexture,
  se reduce a 640x360 en un FBO, se lee con glReadPixels y va a Agora como RGBA. **Funciona**
  junto a la grabación 1080p a 8 Mbps: llegan 25 fps, se empujan 12/s, Agora codifica por
  hardware y envía 11 fps a ~300 kbps.
- **Audio:** un AudioRecord único reparte a AAC y a Agora sin perder ninguna lectura.
- **Arreglo de la sonda:** al desarmar, MainActivity (la pantalla de inicio) rearmaba el anillo
  y le quitaba la cámara. Ahora `RecordingActivity.arm` se aplaza con `SondaDirecto.ocupaLaCamara`
  y `start()` (grabar) siempre le gana a la sonda.
- **Sonda GL, 10 min completos:** el mp4 1080p sale a 25,00 fps con 0 huecos (15028 fotogramas
  en 601 s). Directo a 10-12 fps y ~315 kbps, por hardware. Audio sin pérdidas. Batería de
  40,9 a 43,8 °C y zona más caliente de 55,2 a 58,8 °C, todavía subiendo; todo cargando por USB.
  Resultados en `C:\Users\lilia\BodyCamBackups\sonda_directo_gl_2026-11-22_*`.
- **Arreglo (b) de key_rejected** (aprobado por el usuario): `ChunkedUploader` trata el recibo
  `key_rejected` como no entregado (`rejection=key_rejected`) sin tocar el token. Vídeo, fotos y
  transcripción ya no vuelven a la cola con ese rechazo, y se avisa al teléfono con
  UPLOAD_REJECTED. Compila y está instalado, pero aún no se ha visto ningún rechazo real.
- **Unidad:** los 42 incidentes viejos quedan cancelados (marca `upload.cancelled`, sin borrar
  nada). `upload.conf` apunta a `https://nexus.aeriaone.com/files/` y `/api/`, sin el
  stub-token; el anterior queda en `upload.conf.stub-2026-11-22`.
- **`/files` en producción** caía en el panel (308 y luego 307 a /login): al nginx le faltaba
  `location /files`. El backend ya lo ha añadido; falta que el usuario haga commit/push y
  `./redeploy.sh nginx`.
- **Clave:** los trust-anchors del servidor publican `srv:dev-2026-08`, la de pruebas. Con
  `EVIDENCE_REJECT_DEV_KEYS` encendido, todo lo de la W1 acabará en `key_rejected`.

---

## 2026-11-21 — La W1 conectada: lleva la build del 30-sep y sube a un stub que no existe

Solo lectura por adb, sin cambiar nada en la unidad:

- **Build:** 1.4 (versionCode 5), debug, instalada el 2026-09-30. Sin Whisper (no hay
  `libwhisper` ni `Transcriber`) y sin la regla de https. **La unidad nunca ha transcrito**:
  ni el cifrado ni la regla de https tienen que ver con que falte la transcripción en el teléfono.
- **Destino:** `upload.conf` = `http://192.168.0.14:1080/files/` con `stub-token`, el stub de la
  LAN, no aeria-nexus. Hay 42 incidentes: 13 entregados (antiguos) y 29 que fallan en bucle
  con «Failed to connect».
- **Clave:** los `.fev` llevan `ks:falcon_evidence_v1` y `srv:dev-2026-08`. Contra aeria-nexus con
  `EVIDENCE_REJECT_DEV_KEYS` acabarían en `key_rejected`, que la unidad aún no sabe manejar.
- **Sonda del directo:** no lanzada; hace falta instalar la debug de dev_cifrado, y eso lo
  decide el usuario.

### Próximo paso

Que el usuario decida si se actualiza la W1 a dev_cifrado y con qué `upload.conf` (https del
backend real) y qué hacer con la clave dev. Después, la sonda y la prueba de la transcripción.

---

## 2026-11-20 — La transcripción ya no llega al teléfono ni al panel: diagnóstico desde el código

El usuario sospecha del cifrado. Revisado sin cambiar nada (la W1 no estaba conectada):

- **Whisper no pierde su entrada.** Se encola sobre el MP4 en claro antes de cifrarlo, y el
  claro no se borra (`DELETE_PLAINTEXT = false`; además la retención espera a
  `necesitaElVideo`). El JSON va al almacenamiento privado y el `.fev`, a la sdcard.
- **El comando BT `TRANSCRIPT`** busca en la ruta privada nueva y muda allí los JSON antiguos.
  `UPLOAD_LIST` sigue informando `transcript`.
- **Sospechoso principal:** desde a6c7e2e (29-oct), `UploadConfig.segura()` descarta las
  `base_url`/`api_url` con `http://`, salvo en debug hacia una IP privada; en release además
  se bloquea el tráfico en claro. Con un `upload.conf` en `http://` no se sube nada, ni
  vídeo ni transcripción.
- **Otros caminos:** `TRANSCRIPT_READY` y la subida solo salen si el JSON se llega a cifrar.
  El sello (2-nov, sin commitear) podría estar haciendo que el backend rechace la subida.
- **Segundo sospechoso (confirmado en el código):** la clave de Nexus compilada es `dev-2026-08`.
  Con `EVIDENCE_REJECT_DEV_KEYS` encendido, el backend responde `key_rejected` y no guarda nada.
  La W1 no trata ese caso: da la pieza por entregada y no la reintenta nunca.
  Según el backend, el sello no rechaza nada.

### Próximo paso

Con la W1 conectada: ver `upload.conf` y qué build lleva, y lanzar
`adb logcat -s Transcriber AudioPcm FalconUpload FalconUploadCfg FalconChunk FalconCrypto FalconServer`.
Buscar «rechazada: hace falta https://» y «transcripción entregada». Preguntado al
backend si los vídeos siguen llegando desde el 29-oct.

---

## 2026-11-20 — Consulta del backend: directo de supervisión desde el Live Map. Sin código

La sesión del backend preguntó si la W1 puede emitir vídeo a petición del panel, sin
que sea un SOS y con varios agentes a la vez. Respondido por SendMessage, sin programar nada:

- **Hoy:** el botón 133, `STREAM_START` y los paneles pasan todos por
  `LivestreamService.start()`, que **es un SOS** (tono, micro, LED amarillo, `sos/start`).
  Emite a 640x480, 15 fps y 700 kbps. Además suelta la cámara con `disarm()`: si había un
  incidente grabando, **lo cierra**.
- **Propuesta:** `LIVE_START:<req>:<dur>` / `LIVE_STOP:<req>` / `LIVE_ENDED`, sin SOS y sin
  micro, con tope de duración en la propia unidad; un SOS tiene prioridad sobre el live.
  Agora se alimentaría con fotogramas de la sesión de captura que ya existe (fuente
  externa), para no perder el pre-roll ni cortar el incidente. Sin medir: hay que
  comprobar si el HAL admite 3 superficies y aguanta 2 codificadores a la vez.
  Plan B: `LIVE_FAIL:recording` mientras se graba.
- **Calidad:** 640x360, 10-12 fps, 350-500 kbps, con dual stream para la cuadrícula.
- **Aviso al agente:** mi opinión es que sí (LED propio y un tono al empezar y al
  acabar); lo decide el usuario.

**Por la tarde.** El usuario decide: avisar al agente (LED propio y tono, sin pedirle
confirmación), CON audio, y sin perder nunca el pre-roll ni cortar un incidente. El backend
adopta el canal aparte `live_<request_id>` (joinChannelEx) y redacta el contrato
`aeria-contracts/live-view.md`; revisado y con 4 observaciones enviadas. Bloqueo real del
audio: en Android 9 el micro tiene un solo cliente. Para tener las dos cosas hay que
sustituir MediaRecorder por AudioRecord + MediaCodec/MediaMuxer y empujar el PCM también a
Agora (1–1,5 semanas). Está pendiente de que el usuario lo decida.

Escrita **`SondaDirecto.kt`** (solo debug, registrada junto a SondaEscuchaPtt). Reproduce
la carga del diseño final: grabador de vídeo + vista previa + YUV 640x360 hacia Agora
(fuente externa), y AudioRecord único repartido a AAC y a Agora, en `falcon_probe_live`.
Cada 10 s mide temperatura, batería, fps y kbps; al acabar, cuenta los huecos del mp4.
`compileDebugKotlin` limpio. **No se ha ejecutado:** la W1 no estaba conectada.

### Próximo paso

1. Conectar la W1 por adb, instalar la debug y lanzar
   `adb shell am broadcast -a com.falconone.bodycamserver.SONDA_DIRECTO --es orden iniciar --ei segundos 600`.
2. Recoger `sonda_directo/` (resumen.txt, muestras.csv) y pasar los números al backend.
3. No tocar Protocol.kt (LIVE_*) hasta que el usuario apruebe el contrato.

---

## 2026-11-02 — Cifrado según el IAM: sello de evidencia (rama `dev_cifrado`)

Encargo de la sesión del backend (aeria-nexus-dc). Contratos: aeria-contracts, CHANGELOG
2026-11-02. Equipo nuevo: con el OK del usuario se pasa el checkout de `main` (viejo) a
`dev_cifrado`. **Compila en debug; sin probar en la W1 ni contra el backend.**

- **Seguimiento IAM:** revisada la columna Bodycam de `Revision-2026-11-01` contra el
  código. Está bien salvo 16, 60 y 65, que pasan de Sin empezar a Parcial (lo apunta el
  backend).
- **Reparos a los contratos, aceptados por el backend:** el comando `AGORA:` pasa a
  `AGTOKEN:` + `AGKEY:` con tiempos relativos (el reloj de la W1 se desfasa); la unidad
  recibe las CA por BT (`CAS:` / `CAS-END:`) y la clave de evidencia (`EVKEY:`), porque
  no abre sesión; una unidad retirada recibe `403 device_decommissioned`.
- **Workflow 37 / EVD-004, sello:** `SelloEvidencia.kt`. Cada `.fev` que se sube
  (manifest, proxy, vídeo, foto y transcripción) lleva `seal`, `seal_sig` y `seal_cert`
  en la metadata tus, firmados con la clave de dispositivo del Keystore. `principal` y
  `binding_id` salen de officer.json (fijado al grabar). `captured_at` es el inicio del
  primer segmento (pre-roll incluido), o la hora de la foto. Sin clave, sin certificado o
  si la firma falla, se sube sin sello y no se bloquea nada.
- **Workflows 15, 19, 20, 53 y 56, ciclo de vida:** `CicloDeVida.kt`. Decidido con el
  backend (P1): las anclas **nunca** entran por BT. La unidad pide ella misma
  `GET /api/iam/trust-anchors` (tras emparejar, cada 6 h como mucho una vez al día y
  antes de renovar) e instala las listas de CA de dispositivo y de usuario y la
  `evidence_key`. `EvidenceKeys` envuelve con la del servidor si la hay; si no, con la
  compilada.
  - Emparejamiento y atadura aceptan cualquier CA de la lista.
  - Renovación con clave nueva cuando faltan 30 días o menos, o si la CA que emitió el
    certificado ya no emite. Reto `RENOVACION` y `POST /api/iam/certificates/renew`,
    firmado con la clave vigente sobre `nonce || csr_der`. El par nuevo va en otro
    alias del Keystore (`aeria.bwc.key.r<ms>`) y el puntero activo se guarda en
    preferencias. El CSR se guarda para que un reintento devuelva el mismo
    certificado. La clave vieja se borra al primer recibo con `seal: verified`, o a
    los 7 días.
  - `device_decommissioned` al subir: destruye las claves `aeria.bwc.key*` y la
    carpeta de identidad, y deja de subir; los `.fev` y la clave local
    `falcon_evidence_v1` se conservan. Una alta nueva por adb levanta la marca.
    `device_quarantined` (solo al renovar): se anota y se reintenta al día
    siguiente. Ninguno de los dos suelta el token del agente.
- **Cuarentena:** la unidad no avisa al agente; lo hace el teléfono, al que le llega
  el 403 al atar o al pedir el token de Agora (decidido con el backend). La retirada
  le llega por `UPLOAD_REJECTED`. `api_url` acaba en `/api/` (confirmado).
- **Agora, token y cifrado (sos-and-proxy.md §2.7):** `AgoraCredenciales.kt` + cambios
  en `LivestreamService` y `BtServerService`. Comandos `AGTOKEN:<token>:<expires_in_s>` y
  `AGKEY:<key_id>:<key_hex>:<salt_b64>:<starts_in_s>:<ends_in_s>`, solo de un teléfono
  acreditado y con el canal v2 cifrado. Responde `AGTOKEN_OK`/`AGKEY_OK` o
  `..._FAIL:<motivo>`. Los tiempos se cuentan con el reloj monótono, nunca con la hora
  de la W1.
  - Cada entrada al canal pone `enableEncryption` (AES_256_GCM2, la clave hex tal cual
    y la sal descodificada), o lo quita si no hay clave, y entra con el token si lo hay.
    Sigue con el uid 10000 + hex del BWC.
  - Token nuevo dentro del canal: `renewToken`, sin salir.
  - Cuando acaba la clave o llega otra que toca: sale y vuelve a entrar. El SOS se
    republica solo; un PTT abierto se cierra y se avisa al teléfono.
  - El token y las claves viven solo en memoria: tras reiniciar, el teléfono los vuelve
    a mandar al emparejar.
- Compila en debug y en release. **Nada probado en la W1 ni contra el backend** (el
  servidor local está apagado hasta la prueba final con aparatos).
- **Para el teléfono (AN):** tiene que mandar `AGTOKEN:`/`AGKEY:` tras emparejar, tras
  cada renovación y con cada clave `next` nueva. `CAS:`/`EVKEY:` ya no existen.

## 2026-10-25 — Cifrado de la evidencia según la Security Feature List (rama `dev_cifrado`)

Encargo de la sesión del backend (aeria-nexus-backend-b5), pedido por el usuario.
Hecho sobre el commit `d5ca753` (Whisper), en la rama nueva `dev_cifrado`. **Compila en
debug y en release; sin probar en la W1** (no estaba conectada) **ni contra el stub**.
Contrato: aeria-contracts, CHANGELOG 2026-10-25 (2) y (3).

- **CRY-002, fotos:** `PhotoEvidence.kt`. Van a `FalconOne/photos/` (con `.nomedia`, sin
  MediaScanner), se cifran a `.jpg.fev` y se suben por tus como un incidente cada una
  (`<BWC>/IMG_<fecha>_<hora>`, `media_type=photo`). Retirado el multipart antiguo.
- **CRY-001/COM-003:** nunca `crypto_format=none`. Si falta el `.fev`, UploadService cifra
  antes de subir. Si vuelve a fallar, el incidente espera al siguiente arranque.
- **EVD-002:** `manifest.json`, `officer.json` y `upload.json` pasan a `filesDir`
  (`FalconApp` da el contexto a EvidenceStore). En la sdcard queda `manifest.json.fev`, que
  es lo que se sube. Lo antiguo se muda solo al leerlo.
- **COM-002/AUTH-002:** en release el FileServer solo sirve `/preview/stream`. Nuevo
  comando BT `PREVIEW_TOKEN` (solo con canal cifrado), con un token de un solo uso para
  `?token=`. **No se exige todavía** (`EXIGIR_TOKEN_VISOR=false`) hasta que lo mande el
  teléfono (encargado a aerianexusprototype-79).
- **COM-004:** en release, `http://` descartado en `base_url`/`api_url`,
  `usesCleartextTraffic=false` y nada de `token=` de upload.conf. En debug vale `http://`
  a una IPv4 privada.
- **EVD-007:** el borrado del claro ya no ocurre al cifrar. Lo decide `EvidenceRetention`
  con el recibo firmado (`accepted` y hash propio) y detrás de `DELETE_PLAINTEXT`, que
  **sigue a false**. El proxy se borra con la misma regla.
- **Contrato del 16-oct, ya implementado:**
  - `binding_id` en la metadata y en el manifest;
  - `uploaded_at` con el desfase real;
  - 403 `peripheral_*` sin soltar el token;
  - el recibo se guarda entero.

**Extras aceptados por el backend** (CHANGELOG 2026-10-25 (4)):
- La transcripción en claro pasa a `filesDir`; en la sdcard solo queda su `.fev`.
- La evidencia sale de la galería: sin MediaScanner y con `.nomedia` en `incidents/`.
- Ficheros del modelo anterior (`IMG_*.jpg`, `VID_*.mp4`): **no se borran**.
  `LegacyEvidence` los lista en el log y les pone al lado una copia `.fev` al arrancar.
  Se consultan por BT con `LEGACY_LIST`.

**Pendiente:**
- Probar todo en la W1 contra el stub y contra el backend.
- Salir del modo transición BT (COM-001) cuando el canal v2 esté probado con el
  teléfono. Sin prisa, según el backend.
- Agora: esperar al contrato del backend.
- Decidir qué se hace con el claro de los ficheros antiguos: lo decide el usuario o el
  manager.

---

## 2026-10-10 — Cierre: alta de la unidad y atadura, hablado con el backend. Sin código

Entrada de cierre de jornada. **En este repo no se ha tocado código el 9 y 10-oct por
este tema**: solo intercambio con la sesión del backend (`aeria-nexus`, rama
`dev_whisper_text`, commit `498cd98`). Lo del backend va tal como lo cuenta su sesión,
sin comprobar aquí.

### Lo que queda claro

- **Reenrolamiento de agentes** (`409 reenrollment_not_authorized` en
  `/api/iam/users/enroll`): no afecta. La app de la unidad no llama a ningún endpoint de
  enrolamiento por HTTP.
- **El alta de la unidad ya va contra el IAM real** desde el 29-sep, con
  `tools/alta-bodycam-iam.sh`, pero **desde un PC por adb**. Falta la vía sin cable, por
  el teléfono (`PROV_CSR` / `PROV_CERT`, plan del 28-sep): **sin implementar**.
- **`POST /api/iam/bindings` lo llama el teléfono**, con su sesión (contrato
  `iam-session.md` §6.1 y §6.2). La unidad no tiene sesión propia: cero cambios aquí.
  Propuesto por esta sesión y recogido así por el backend; el usuario no lo ha
  confirmado expresamente.
- **El 409 de `POST /api/iam/devices/enroll` lleva `code`** (backend, hecho):
  `device_already_enrolled` si el CSR trae la misma clave que ya tiene certificado (es
  esta unidad, nada que hacer); `device_id_in_use` si trae otra (unidad reinstalada o
  choque de `BWC-xxxx` entre dos unidades; el backend no los distingue, decide una
  persona). Contrato en `aeria-contracts/iam-session.md` §4.1 y CHANGELOG del 9 y
  10-oct, **sin commitear** allí.

### Sin decidir por el usuario. No implementar nada que dependa de esto

1. Si `devices/enroll` acepta una sesión con alcance de admin en lugar de
   `IAM_ENROLLMENT_TOKEN`, para el alta por el teléfono. Hoy no: con el secreto puesto,
   un token de sesión da 401. Propuesta del backend: solo `device_kind=bodycam` y solo
   admin.
2. Cómo se autoriza el reenrolamiento de una unidad reinstalada (mismo `BWC-xxxx`, otra
   clave). Hoy solo se desbloquea marcando el dispositivo `revoked` a mano en `/admin/`.
   `POST /api/iam/revocations` **no** sirve: deja el `BWC-xxxx` revocado para siempre.

### Sin commitear y sin probar en aparato (rama `dev_whisper_text`)

Todo lo de las dos entradas de abajo sigue solo en disco: la transcripción con Whisper
(2-oct: `Transcriber.kt`, `WhisperNative.kt`, `AudioPcm.kt`, `app/src/main/cpp/`,
`app/src/main/assets/`, `docs/TRANSCRIPT-FORMAT.md`) y el rechazo de credencial en la
subida (9-oct: `ChunkedUploader`, `UploadService`, `UploadConfig`, `Protocol`,
`docs/UPLOAD-PROTOCOL.md`). Compila; **nada probado en la W1 ni contra el backend**.

### Próximo paso

1. Commit del usuario de lo pendiente en `dev_whisper_text`.
2. `tools/alta-bodycam-iam.sh`: leer el `code` del 409 y dar por buena la unidad con
   `device_already_enrolled`; dejar el aviso para `device_id_in_use`. Ofrecido al
   usuario, sin respuesta; no depende de las dos decisiones.
3. `PROV_CSR` / `PROV_CERT`: solo cuando se decida el punto 1.
4. Probar en la W1 la transcripción y el rechazo de credencial.

---

## 2026-10-09 — Subida rechazada por la credencial: motivo al teléfono y quién grabó

A raíz de las altas desde el panel y la suspensión de perfiles del backend
(`aeria-contracts/iam-session.md` §3.1, §5.7, §9). **Compila; sin probar en la W1 ni
contra el backend.** Nada commiteado.

- La unidad no mira roles ni alcances: los tres niveles no la tocan.
- `ChunkedUploader`: un 401/403 en POST, HEAD o PATCH deja el motivo en
  `Outcome.rejection` (cabecera `X-Error-Code`, si no `code` del cuerpo, si no
  `unauthorized`).
- `UploadService`: el motivo va al recibo (`"rejected"`), a la notificación y al
  teléfono: `UPLOAD_REJECTED:<INC>:<motivo>` y campo `"rejected"` en `UPLOAD_LIST`.
- `baseMetadata()`: clave nueva `officer_user_id` (el principal de quien grabó), para
  que el backend deje de atribuir por la sesión que sube (§9.4).
- Documentado en `docs/UPLOAD-PROTOCOL.md` §5 y §5.1, y el contrato entre repos en
  `aeria-contracts/upload-protocol.md` §5.3.
- **Un rechazo ya no se reintenta** (`ChunkedUploader`): corta al primer 401/403 y la
  sesión tus se conserva. Si el backend da un motivo que no sea `insufficient_scope`,
  `UploadConfig.rechazar()` suelta el token y guarda el motivo en `rechazadoPor`;
  mientras tanto no sube nada (tampoco con el token de upload.conf) y todos los
  pendientes enseñan ese motivo. Lo limpia el siguiente `TOKEN:`.
- **El token sobrevive a la caída del Bluetooth.** Se retira al caducar, con
  `TOKEN_CLEAR`, por rechazo, o cuando se acredita OTRO teléfono
  (`UploadConfig.retirarSiNoEsDe`, desde `procesarEmparejamiento`).

### Pendiente

- **El teléfono (AeriaNexusPrototype) aún no entiende `UPLOAD_REJECTED` ni `rejected`.**
- Decidido por el usuario, sin hacer: el SOS de un agente suspendido debe llegar (es
  del backend; `SosNotifier` sigue mandando el token tal cual y no lee el motivo).
- Aplazado a después del piloto: mandar la declaración firmada de la atadura con la
  subida (hoy `officer_user_id` va sin firma).
- Solo se avisa del rechazo del vídeo; el de la transcripción queda en su recibo como
  error, sin motivo.

---

## 2026-10-02 — Transcripción del audio con Whisper (rama `dev_whisper_text`)

Rama nueva desde `dev_device_owner`. **Compila y empaqueta; sin probar en la W1**, que no
estaba disponible. Nada commiteado.

### Lo que decidió el usuario

- Transcriben **las dos apps**, cada una sus grabaciones, **al cerrar el vídeo**, con
  autodetección de idioma. El agente lee el texto **en el teléfono** (también el de la
  unidad). La escena (lo que se ve) la describe el LLM del backend con el vídeo.
- Flujo: parar → "Transcribing…" → el JSON sube **ya**, se suba o no el vídeo → pregunta
  de subir el vídeo. **Tope de 90 s**: pasado, sale la pregunta y la transcripción sigue
  en segundo plano.
- whisper.cpp **v1.9.4 copiado** en `app/src/main/cpp/whisper.cpp` (núcleo + ggml-cpu,
  ver su `VERSION`); modelo `ggml-tiny-q5_1` **dentro del APK**. La bodycam transcribe
  ella misma (se descartó mandar el audio al móvil).

### Lo que hay

- `WhisperNative.kt` + `cpp/whisper_jni.cpp`: modelo leído en streaming desde assets.
  NATIVE off → armv8-a (el A53 no tiene dotprod ni fp16); `-O3` también en debug.
- `AudioPcm.kt`: AAC del MP4 → PCM mono 16 kHz a fichero (no cabe en el heap).
- `Transcriber.kt`: trozos de 60 s cortados en el medio segundo más silencioso; si se
  graba otro incidente abandona el trozo y lo repite al parar. Marca
  `transcript/pending.json` para retomar tras reiniciar (solo lo marcado). Cifra en
  FEVD; si falla el cifrado, **no sube en claro** y reintenta.
- `UploadService`: `kind=transcript`, por delante de los vídeos en `resumePending`,
  recibo en `transcript/upload.json`. `baseMetadata()` extraído.
- Bluetooth (§7): `TRANSCRIPT_READY:<id>`, `TRANSCRIPT:<id>` → JSON en una línea,
  `TRANSCRIPT_ERROR:<id>:<motivo>`, campo `transcript` en `UPLOAD_LIST`, `unit_id` en
  `STATUS`.
- `RecordingOverlay`: pantalla "Transcribing…" con porcentaje y cuenta atrás.
- APK debug: 74 MB (modelo 32 MB + .so de 2,9 y 2,1 MB).

### Contrato

Canónico en `aeria-contracts/transcript-format.md` (+ `upload-protocol.md` §5-§6 y
CHANGELOG del 2-oct); `docs/TRANSCRIPT-FORMAT.md` es copia. Acordado con la sesión del
móvil, que propuso M4A, `recorded_by`, `incident_id` nulo, `TRANSCRIPT_ERROR` con id y
`unit_id` en STATUS. El backend acepta `kind=transcript` (rama `dev_whisper_text` de
aeria-nexus).

### Próximo paso

En la W1: tiempo por minuto de audio, RAM, ABI del userland (¿32 o 64 bits?) y
**frecuencia del AAC grabado** (no se fija `setAudioSamplingRate`; a 8 kHz Whisper
empeora). Con eso, ajustar el tope de 90 s y probar el circuito con el móvil.

---

## 2026-09-29 — El BWC sale del serial; contestar al SOS por voz

### BWC derivado del serial (decidido por el usuario, antes del alta en el IAM)

- **`BodycamIdentity.bwcId`**: `BWC-` + 4 cifras hex del SHA-256 de `Build.getSerial()`.
  La W1 conocida (serial `30393016471440`) pasará a ser **`BWC-7D6F`**, uid de Agora
  **42111** (antes `BWC-896E` / 45182, aleatorio).
  - Qué arregla: reinstalar o borrar datos ya **no cambia el id** ni deja la credencial
    del IAM huérfana.
  - Qué NO arregla: el choque entre unidades sigue siendo de 16 bits (~0,7 % con 30).
    Alargarlo cambiaría el uid de Agora en las dos apps; se descartó.
  - Seriales genéricos (`unknown`, `0123456789ABCDEF`, todo el mismo carácter) o sin
    permiso: se sigue con el id guardado, o uno aleatorio si no hay ninguno.
  - Un id guardado solo se cambia por el del serial si **no hay certificado emitido**
    (emisor ≠ sujeto y emisor sin `OU=Test`). Tras el alta en el IAM, el id no se mueve.
    La W1 tenía un certificado de la CA de pruebas del 7-sep y la primera versión
    la dejaba en BWC-896E: por eso se excluye `OU=Test`.
- **`READ_PHONE_STATE`** en el manifiesto (solo para el serial). El device owner se lo
  concede solo en `aplicarPoliticas`; sin kiosco lo concede el guion.
- **`tools/alta-bodycam-iam.sh`**: concede el permiso y reinicia la app antes del CSR,
  y **para el alta si el BWC ya lo tiene otra unidad** de la tanda o del registro.
- El formato `BWC-XXXX` y la regla del uid no cambian: el móvil no tiene que tocar nada.
- **VERIFICADO EN LA W1:** `Build.getSerial()` = serial de adb, y el log dice
  `Identidad BWC-896E sustituida por la del serial: BWC-7D6F`.

### Alta de la W1 contra el IAM: HECHA (opción B)

- `tools/alta-bodycam-iam.sh 30393016471440` con el backend local (`runserver 0.0.0.0:8000`,
  sin `IAM_ENROLLMENT_TOKEN`): `✔ BWC-7D6F dada de alta; certificado hasta 2027-09-28`.
- En la unidad: `Certificado instalado para CN=BWC-7D6F, OU=QPD`, emitido por `AeriaOne
  Device Identity CA`, `Prueba de posesion: true`. El ancla `ca.pem` tiene la huella
  `AC:29:0D:…:A5:00`, la misma que dio la sesión AN; `user-ca.pem` es `AeriaOne User Identity CA`.
- **La W1 no tiene red** (`Active default network: none`): se queda intentando entrar en
  Agora y no podrá subir. Hace falta Wi-Fi antes de BC-1 (SOS, PTT y wf 40).

### Contestar al SOS: voz por PTT en el directo (decidido por el usuario)

Pregunta: el agente A emite SOS (vídeo + micro) y los demás le ven y le oyen, pero no
pueden contestarle. **Es posible y casi todo existe ya:**
- Todos los teléfonos están en el canal como broadcaster; el PTT del móvil publica el
  micro y anuncia `ptt_on`, y quien lo recibe (también el emisor del SOS) abre ese audio.
- La W1 escucha todo el canal siempre (`autoSubscribeAudio = true`, verificado el 15-sep).
- **Falta en el móvil:** el PTT solo está en Operations y se corta al salir de ella
  (`onDispose`); en la pantalla del directo del SOS no hay forma de hablar.

Encargado a la sesión AN (botón PTT de mantener en el directo, quién habla, audio en el
emisor). **Tarea BC:** probar en la W1 que durante su SOS, con micro abierto y altavoz,
la voz entrante no se acople.

### Versión piloto sin identidad (para el manager)

El manager prueba en otro país, **sin ordenador**, con APK de release y sin alta: no
conecta porque el alta de la bodycam solo va por adb (órdenes `bwc_*`, solo en debug) y el
teléfono necesita `upload.conf` puesto por adb. Encender el backend no lo arregla.

Lo que se encontró al mirarlo: **con los dos aparatos sin alta, el enlace ya funciona en
el modo transición.** El teléfono sin certificado no empareja, marca `NO_SOPORTADO` y
manda los comandos en claro. La W1 los acepta porque `EXIGIR_CANAL_CIFRADO = false`.
- Qué funciona así: grabar, SOS, PTT y mando.
- Qué no: atadura con nombre, token prestado ni subida.
- En el teléfono la release ya lleva `SIMULADOR_CONFIANZA_EN_RELEASE=true` en
  `local.properties`: el manager entra eligiendo el estado en el selector del borde
  izquierdo, sin alta ni PIN.

Hecho:
- **Bodycam:** flag `PILOTO_SIN_IDENTIDAD` (de `local.properties`, por defecto `false`).
  `EXIGIR_CANAL_CIFRADO` queda como `EXIGIR_CANAL_CIFRADO_FUERA_DEL_PILOTO && !PILOTO`,
  para que endurecer el canal más adelante no rompa las unidades del manager.
- **Teléfono:** no se toca, porque ya lo cubre el simulador en release.
- **Compila** (lo compiló el usuario; a la sesión le bloquearon ese paso por permisos).
  **Sin probar:** no hay teléfono sin alta con el que probarlo, porque el Samsung está
  dado de alta. La sesión AN confirmó en el código que su vigilante de caducidad no
  bloquea a un teléfono sin certificados.

Para generar las APK del piloto:
- Bodycam: `PILOTO_SIN_IDENTIDAD=true` en `local.properties` y `assembleRelease`.
- Móvil: `assembleRelease` con `SIMULADOR_CONFIANZA_EN_RELEASE=true`, que ya está puesto.
- Hay que desinstalar las anteriores solo si la firma no coincide.

Instrucciones para el manager:
1. **Reiniciar la bodycam justo antes de buscarla:** solo es visible 5 min al arrancar
   (14-sep). Es la causa más probable de "no conecta".
2. En la bodycam, aceptar los permisos que pida en su pantalla la primera vez.
3. En el móvil, elegir el estado activo en el selector de confianza, buscar la bodycam
   y conectar. Saldrá como enlace sin autenticar, y es lo esperado.

### Mañana: alta de la bodycam a través del móvil (sin adb). Qué hace falta para empezar

1. **Backend accesible desde internet, separado del de desarrollo.**
   - Con HTTPS, su propia base de datos y sus propias CA, e `IAM_ENROLLMENT_TOKEN` puesto.
   - Opciones: el `deployment/` del backend en un servidor (lo decide quien lleve el
     backend), o, provisional, una segunda instancia en este PC detrás de un túnel.
   - **Decisión del usuario:** cuál de las dos, y el dominio.
2. **Cómo recibe el móvil la dirección del backend sin adb:** campo en la pantalla de
   alta, o dirección incluida en la versión piloto. Decisión del usuario; la propuesta es
   incluida en el piloto, con campo como respaldo.
3. **Protocolo nuevo por Bluetooth**, lo hace una sola sesión en los dos repos:
   - `PROV_CSR`: la unidad sin alta manda su CSR.
   - El móvil, con sesión y PIN, lo lleva a `iam/devices/enroll`.
   - `PROV_CERT`: el móvil devuelve el certificado y las dos anclas.
   - La unidad comprueba que la clave es suya, como hoy en `bwc_cert`.
   - Añadir el punto al agente de coherencia.
4. **Quién puede dar de alta una unidad:** propuesta, cualquier agente con sesión abierta;
   el backend puede restringirlo por alcance. **Pregunta para el backend:** si
   `iam/devices/enroll` acepta el token de sesión del agente en lugar del secreto de alta.
5. **Riesgo que hay que aceptar:** en el paso de alta el enlace Bluetooth aún no está
   autenticado (la unidad todavía no tiene certificado). Lo mitigan la proximidad física
   y que decide el backend.
6. Estimación: 1,5-2 días, más el backend publicado.

---

## 2026-09-29 (PLAN) — Reparto del día: dos sesiones en paralelo, workflows sin backend

Escrito el 28-sep por la noche. **El mismo texto está en el DEVLOG de los dos repos.**
Objetivo de 2 días: el código de 6-8 workflows más y 3-4 verificados en aparatos. Lo
que solo compile se apunta como "compila, sin probar", no como terminado.

### 0 · Antes de paralelizar (el usuario, ~30 min)

1. **Commit en los dos repos.** Hoy hay trabajo de dos sesiones sin commitear mezclado
   en los mismos ficheros: BodyCamServer `dev_device_owner` (token prestado, agente
   atado, workflow 31 v2) y Aeria Nexus `dev_back_connection` (sesión, token, workflow
   31 v2). Trabajar en paralelo encima de eso es arriesgado.
2. **Anclas de la W1: opción B** (ver abajo), salvo que se decida otra cosa. Sin esto
   no se prueba nada que pase por el emparejamiento.
3. Tener conectados **la W1 y un teléfono dado de alta contra el backend** (Samsung).

**Las anclas, en corto.** La W1 valida al teléfono con `files/identity/ca.pem` (y la
atadura con `user-ca.pem`), que son de la CA de pruebas; el backend firma los teléfonos
con `qpd-device-ca`/`qpd-user-ca`. Y la W1 presenta un certificado de la CA de pruebas,
que un teléfono con las anclas del backend tampoco aceptaría. Tres salidas:
- **A · Solo las anclas del backend en la W1, por adb.** La W1 aceptaría al teléfono,
  pero su propio certificado seguiría siendo de la CA de pruebas: media solución.
- **B · Alta de la W1 contra el IAM (recomendada).** El backend ya lo soporta sin
  tocarlo: `POST /api/iam/devices/enroll` con `device_kind` bodycam respeta el
  `BWC-xxxx` y devuelve el certificado y las **dos** anclas. En la W1 ya existen las
  órdenes por adb (`bwc_enroll`, `bwc_cert`, `bwc_anchor`, `bwc_user_anchor`). Falta
  llevar el CSR al endpoint con el secreto de enrolamiento. Aprox. 1 h.
- **C · Que el backend firme con la CA de pruebas.** Toca el backend y rebaja su PKI. No.

**Añadido tras revisarlo la sesión AN (28-sep, noche).** Con la opción B la W1
presentará un certificado de `qpd-device-ca`, pero el teléfono la valida con su ancla de
periféricos (`perifericos.ca.pem`), que hoy solo se instala por adb con la CA de pruebas:
**no guarda el `device_ca_pem` que le devuelve su propio alta**. Sin arreglarlo, el
teléfono rechazaría a la W1 ya dada de alta. Es la tarea **AN-0**, que va antes de BC-1:
guardar esa ancla al darse de alta y conseguirla para el Samsung, ya dado de alta, sin
repetir el alta o por adb. La sesión AN avisa cuando esté.

### Sesión BC — BodyCamServer (dueña del adb de la W1)

1. **Alta de la W1 contra el IAM (opción B)** con `tools/alta-bodycam-iam.sh` (hecho el
   28-sep, sin probar; ver la entrada 2026-09-28 (2)) y prueba de punta a punta con el teléfono:
   emparejamiento v2 y canal cifrado (wf 31), atadura con nombre real (33/34), token
   prestado y subida al backend (40). Coordinar con la sesión AN el turno del teléfono.
   Si todo sale, proponer al usuario `EXIGIR_CANAL_CIFRADO = true`.
2. **Wf 61 en la unidad: diario de auditoría local.** Portar `AuditoriaLocal` del móvil
   (HMAC encadenado con clave propia del Keystore). Eventos: emparejamiento, atadura,
   token, grabar/parar, SOS, subida, cancelación, apagado. Hoy la unidad no tiene ninguno.
3. **Wf 30 en la unidad: fin de turno.** Hoy `FIN_DE_TURNO` solo se registra. Que desate,
   retire el token y lo apunte en el diario del punto 2.

### Sesión AN — Aeria Nexus (dueña del teléfono)

1. Ayudar a la prueba del punto BC-1 con el teléfono cuando la sesión BC lo pida.
2. **Wf 53: certificado que caduca en plena grabación.** Política local con periodo de
   gracia mientras se graba.
3. **Wf 51: grabación sin red, gobernada.** Conjunto cerrado de lo que se permite sin red,
   en vez de "todo funciona offline sin control".
4. **Wf 66: detectar el reseteo de fábrica** y exigir alta nueva en vez de seguir con
   carpetas huérfanas.
5. Si sobra tiempo, **wf 46**: el evento de auditoría ya existe desde el 15-sep
   (`EVIDENCIA_VISUALIZADA` y los de bóveda); lo que falta es el permiso de visionado
   por política.

### Compartidos: una sola sesión hace las dos puntas

- **Wf 37 + 36: firma y procedencia de la evidencia.** Toca el formato que leerá el
  backend en el wf 41, así que va en una sola sesión (la BC, tras su punto 1) y con
  entrada nueva en `docs/CRYPTO-FORMAT.md`. **Decisión previa del usuario:** qué clave
  firma. Propuesta: cada aparato con su clave de identidad (la BWC en la bodycam, la del
  terminal en el móvil) y el agente dentro de lo firmado, por la atadura.
- **Wf 21 (cadena de build: SAST, SCA, secretos)** si queda hueco: no toca código de las
  apps; puede ir a un subagente en su propio worktree.

### Reglas del día

- Cada sesión escribe solo en su repo. Si un cambio toca el protocolo entre las dos, lo
  hace una sola sesión en los dos lados y avisa a la otra antes (como el 28-sep).
- La W1 por adb es de una sesión a la vez: la BC. Las pruebas en aparatos van por turnos.
- Al cerrar: agente `coherencia-bodycam-movil` (ocho puntos), DEVLOG de cada repo y horas
  al libro del manager (filas libres 57-65, una fila por app y bloque).

---

## 2026-09-28 (2) — Alta de las W1 contra el IAM (opción B) y lo que rompía con varias unidades

### Por qué

El usuario eligió la opción B de las anclas: que las W1 pidan su certificado al mismo
backend que los teléfonos. Y pidió tener en cuenta que en pruebas habrá **varias bodycams,
varios agentes y varios teléfonos** a la vez.

### Hecho

- **`tools/alta-bodycam-iam.sh`**. Sin seriales, da de alta todas las bodycams conectadas.
  Por unidad: la W1 deja su CSR (sin regenerar la clave si ya existe), el CSR va a
  `POST /api/iam/devices/enroll` como `device_kind=bodycam`, y el certificado y las **dos
  anclas del tenant** vuelven a la unidad, que comprueba la posesión de la clave.
  - Es **idempotente**: una unidad cuya ancla ya es la del backend se salta.
  - Distingue el 409 (ese BWC ya está dado de alta) y el 401 (falta `IAM_ENROLLMENT_TOKEN`).
  - `--telefonos S1,S2` instala el ancla del backend en teléfonos ya dados de alta, como
    el Samsung.
  - Deja un registro serial ↔ BWC en `tools/altas-iam/`, que no va a git.
- **Los incidentes llevan la unidad en la subida: `incident_id = BWC-896E/INC_000038`**
  y `unit_id` nuevo.
  - Por qué: el backend junta las piezas por (dispositivo de la sesión, `incident_id`), y
    el dispositivo de la sesión es el **teléfono** que presta el token. Con varias unidades
    en rotación, el `INC_000005` de dos bodycams usadas por el mismo agente se fusionaba
    en un solo incidente.
  - En disco, en UPLOADS y en el teléfono el id sigue siendo el corto.
  - Documentado en `docs/UPLOAD-PROTOCOL.md`. No hace falta tocar el backend.

### Revisado para varias unidades, y ya correcto

- **Uid de Agora:** uno por unidad (14-sep).
- **Qué bodycam usa cada teléfono:** la elige el teléfono por MAC (14-sep).
- **Clientes Bluetooth:** la W1 atiende uno a la vez.
- **A quién sirve la cámara:** a quien la ata con su firma, y la atadura muere al caer el
  enlace.
- **Confianza entre aparatos:** con la opción B todos los teléfonos y bodycams del tenant se
  fían entre sí; a quién sirve cada cámara lo decide la atadura.

### Pendiente y riesgos

- **Sin probar**: no había ninguna W1 conectada ni el backend levantado. Probado sin aparato:
  la sintaxis del guion, la lectura del CSR, el JSON de la petición y de la respuesta, y
  las rutas en Git Bash (se corrigió un fallo: python, openssl y curl no entendían `/tmp/...`).
- **El `BWC-xxxx` es aleatorio de 16 bits** (`BodycamIdentity.bwcId`), no sale del serial
  como cree el backend.
  - Con 20 unidades, la probabilidad de que dos coincidan es del 0,3 %. El alta lo detecta
    (409), pero no lo arregla.
  - Desinstalar la app (o borrar sus datos) cambia el BWC y deja la credencial vieja
    huérfana en el backend.
  - `install -r` no le afecta.
- **Las órdenes de alta por adb solo existen en APK de depuración.** Si las pruebas van con
  release, hay que dar otra vía.
- **Cada W1 necesita su `upload.conf`** apuntando al backend. Hoy se pone a mano por adb.
- La tarea **AN-0** del teléfono sigue haciendo falta para los teléfonos que se den de alta
  a partir de ahora.

---

## 2026-09-28 — El canal Bluetooth con el teléfono va cifrado (workflow 31, v2)

### Por qué

El RFCOMM entre el teléfono y la W1 iba en claro. Desde el 25-sep por él viaja el
token de la sesión del agente (`TOKEN:<jwt>:<segundos>`), que vale para subir a
AeriaOne con todos los alcances del agente, y cualquiera con un receptor Bluetooth
cerca podía leerlo. Es el paso 6 del workflow 31, el siguiente de la lista
«Sin-backend-YA»: las dos puntas son nuestras.

### Hecho (en las dos apps, que tienen que ir juntas)

- **Emparejamiento v2 (`AERIA-BWC-2`).** `AUTH_HELLO` y `AUTH_ID` llevan un quinto
  campo: una clave pública ECDH P-256 **efímera**, de una sola conexión y fuera del
  Keystore (las claves de identidad son de firma y no sirven para acordar secretos).
  Las dos efímeras entran en la transcripción que firma cada extremo: quien estuviera
  en medio no puede cambiarlas por las suyas sin romper las dos firmas.
- **`CanalCifrado.kt`, idéntico en los dos repositorios** (solo cambia el `package`).
  Tras `AUTH_OK` cada línea viaja como `S:<base64>` con AES-256-GCM. Una clave por
  sentido (HKDF-SHA256 del secreto ECDH, con los dos nonces de sal) y el IV es un
  contador implícito: una trama repetida, quitada, reordenada o devuelta a quien la
  mandó no descifra, y **un solo fallo rompe el canal** y se corta la conexión.
- **Modo transición (decisión del usuario, 28-sep).** La bodycam sigue aceptando v1
  (autentica sin cifrar) y comandos en claro de un teléfono que no se empareja,
  porque sus anclas son las de la CA de pruebas y el backend firma los teléfonos con
  otras: exigirlo ya dejaría la W1 sin nadie que la maneje. El interruptor es
  `EXIGIR_CANAL_CIFRADO` en `BtServerService.kt`, hoy `false`.
- **Lo que sí se exige ya:** `TOKEN` solo por el canal cifrado (`TOKEN_FAIL:hace
  falta el canal cifrado`). Con el canal puesto, una línea en claro se rechaza en los
  dos extremos.

### Detalle de este lado

- `Emparejamiento.kt`: acepta v1 (4 campos) y v2 (5 campos); en v2 acuerda el canal
  (`canalAcordado`) al acreditar al teléfono y olvida la privada efímera.
- `BtServerService.kt`: `AUTH_OK` sale en claro y el canal se activa en el mismo
  cerrojo que `send()`, para que ningún `BTN_*` de otro hilo se cuele en medio;
  `abrir()` descifra cada línea entrante; `send()` cifra línea a línea. Un segundo
  emparejamiento dentro de un canal ya acordado se rechaza.

### Pendiente

- **Sin probar con hardware.** Las 13 pruebas JVM del lado del teléfono pasan
  (`EmparejamientoBodycamTest`, con una bodycam de referencia que es espejo de este
  `Emparejamiento.kt`), pero el código de ESTA app no tiene pruebas propias: la
  coincidencia byte a byte con el teléfono se confirma en el primer emparejamiento real.
- No se podrá probar de punta a punta hasta **alinear las anclas** de la W1 con las
  CA del backend (ver 25-sep (3)). Después, pasar `EXIGIR_CANAL_CIFRADO` a `true`.

---

## 2026-09-25 (3) — Prueba en la W1 sin teléfono: lo de "sin agente" funciona, y un fallo arreglado

Rama `dev_device_owner` (los cambios de hoy se replicaron aquí desde `dev_install_assistant`;
el asistente de instalación queda aparcado). APK debug 1.4 instalado con `install -r`: la
identidad de la unidad (`files/identity`) sobrevive.

### Verificado en la W1 (sin teléfono, así que sin atadura)

- Grabar con el botón simulado (`SIDE_KEY_INTENT 134`) y parar: `INC_000038` e `INC_000039`.
- `officer.json` = UNASSIGNED / - / NOAGENT; ficheros `NOAGENT_<fecha>_<hora>.mp4`.
- Manifiesto con `officer_name/rank/badge` de `officer.json`.
- **Rótulo quemado en el proxy**, descifrado con `tools/dev-keys`: "Officer: UNASSIGNED /
  Rank: - Badge: NOAGENT". Ya no sale John Smith.

### Fallo encontrado y arreglado

El manifiesto de `INC_000038` llevaba `"officer_user_id": "null"` (**texto**). `Officer.fromJson`
usaba `optString`, que con un null de JSON devuelve la cadena "null". Arreglado con `isNull`;
`INC_000039`, grabado con el arreglo, lleva `null` de verdad.

### Lo que NO se ha podido probar (hace falta un teléfono)

Emparejamiento, atadura con nombre real, token prestado, vigencia por duración. Y hay un
bloqueo previo, **confirmado hoy en la unidad**: sus anclas (`files/identity/ca.pem` y
`user-ca.pem`) son las de la CA de pruebas, y el backend firma con otras (`qpd-device-ca` /
`qpd-user-ca`, claves públicas distintas). Un teléfono dado de alta contra el backend será
rechazado por la W1 en el emparejamiento. Pendiente de decidir cómo se alinean.

### Observaciones de la prueba

- El reloj de la W1 está bien: 21:50 CST (UTC+8) es la misma hora que 15:50 CEST. El
  "desfase de 6 h" era la zona horaria.
- Tras reinstalar, la primera pulsación simulada se perdió: llegó mientras la app se armaba.
- `enabled_accessibility_services` sale `null` en la unidad. No se ha tocado.
- En el incidente quedan el `.mp4` **en claro** junto al `.fev`. No es de hoy, pero es
  evidencia sin cifrar en la tarjeta: revisar cuándo se borra el claro.
- Los dos incidentes de prueba reintentan subir al stub `192.168.0.14:1080` del `upload.conf`,
  que no está levantado. Se pueden cancelar desde el teléfono (pantalla UPLOADS).

---

## 2026-09-25 (2) — Los vídeos van a nombre del agente atado; adiós a "John Smith"

### Por qué

El rótulo del proxy, el overlay, el manifiesto, los nombres de fichero, la subida y el aviso
de SOS salían de `HardcodedOfficer` (John Smith, Corporal, 36975), fuera quien fuese el agente.

### Hecho

- **`Officer.kt`:** fuera `HardcodedOfficer`. Nuevos `SinAgente` (UNASSIGNED / - / NOAGENT) y
  `AgenteDeServicio`, el agente al que sirve la cámara ahora: lo pone `BindingAgente` al
  aceptar un BIND, lo quita el UNBIND o la caída del enlace, y caduca solo al leerlo. Es estado
  de Compose, así que el overlay se repinta solo.
- **Lo rotulado sale de la declaración firmada** (`officer_name/rank/badge`, que el teléfono
  añade desde hoy). Un teléfono antiguo no los manda y se rotula el `user_id`.
- **El incidente congela su agente** al empezar a grabar, en `incidents/<id>/officer.json`
  (`EvidenceStore.guardarOficial` / `oficialDe`). Lo leen el manifiesto (con `officer_user_id`
  nuevo), los nombres de fichero, el proxy y la subida: la grabación sobrevive a un corte del
  Bluetooth y la atadura no.
- **Si empezó sin agente** (Bluetooth caído justo al pulsar) y se ata uno **mientras sigue
  grabando**, el incidente pasa a su nombre. Después de parar, no.
- **Sin agente se rotula UNASSIGNED**, no un nombre inventado. Los incidentes anteriores (sin
  `officer.json`) también salen así en la subida: no se les atribuye nadie.
- El SOS manda la placa del agente atado en ese momento.

### Pendiente

- **Sin probar con hardware**. Depende de la atadura (wf 33/34), que nunca se ha verificado
  en los aparatos: si no ata, todo sale UNASSIGNED.
- ~~Ojo con la hora~~ **Resuelto el mismo día:** la atadura llegaba con `expires_at` absoluto
  del teléfono y la W1 lo comparaba con su reloj (6 h de desfase ya visto → 6 h de vigencia,
  o rechazo si pasaba de 12 h). Ahora `BindingAgente` toma la duración firmada
  (`expires_at − issued_at`, las dos del reloj del teléfono) y la cuenta desde su propio
  reloj. Tope de 12 h, la que firma el teléfono. Lo viejo lo sigue rechazando el nonce de la
  sesión. Sin cambios en el teléfono. Compila; sin probar con hardware.

---

## 2026-09-25 — La unidad sube con el token de la sesión del agente, que le presta el teléfono

### Por qué

La unidad subía con `stub-token` y el backend real exige un JWT de sesión con alcance
`video.upload`: **ningún vídeo de la bodycam llegaba a AeriaOne**. El backend solo abre
sesión al teléfono. De las tres salidas (token reducido emitido por el backend, sesión propia
de la unidad, o usar el del teléfono) **el usuario eligió la tercera** para la demo: no toca
el backend.

### Hecho

- **Comando nuevo `TOKEN:<jwt>:<segundos de vida>`** y **`TOKEN_CLEAR`**; responde `TOKEN_OK`
  o `TOKEN_FAIL:<motivo>`. Solo se atiende con el teléfono **acreditado** (workflow 31), como
  la atadura. Se procesa antes del `Log.d("CMD")`: la línea lleva una credencial.
- **`UploadConfig.token()`** devuelve el prestado mientras viva; si no, la línea `token=` del
  `upload.conf` (solo para el stub). Solo en memoria. Lo usan la subida y el aviso de SOS.
- Segundos de vida y no hora de caducidad: el reloj de la unidad ha ido 6 h desfasado.
- Al recibirlo, `UploadService.resumePending`: lo que esperaba credencial sale en el acto.
- **No se retira al caerse el enlace**: un micro-corte del BT no debe parar un vídeo largo.
  Se retira con `TOKEN_CLEAR` (bloqueo o fin de turno en el teléfono) o al caducar.

### Lo que se acepta con esta decisión

- La unidad tiene **todos** los alcances del agente (no solo `video.upload`) mientras dure la
  sesión: un turno, 8 h.
- El token viaja por un RFCOMM **sin cifrar**.
- En el backend las subidas de la unidad figuran con el **terminal del agente** como
  dispositivo (la metadata sigue diciendo `source=bodycam`).
- La salida limpia es un token reducido ligado al binding, emitido por el backend.

### Pendiente

- **Sin probar con hardware**: no había W1 ni teléfono conectados. Compila.
- Va con la entrada del mismo día en el DEVLOG de Aeria Nexus: las dos apps tienen que ir juntas.

---

## 2026-09-21 (madrugada) — Apagar la unidad apaga también las luces

### Por qué

El usuario apagó la bodycam **mientras grababa** y los infrarrojos se quedaron
encendidos, alumbrando con la unidad apagada. La entrada de más abajo, de esa misma
tarde, arregló el caso de *parar la grabación*; este es otro: al apagar no pasa por
`BtServerService.onDestroy` ni por `ModoNoche.parar()`, y **lo escrito en sysfs no es
estado del proceso** — lo mantiene el kernel y sobrevive a la app. Aquella entrada daba
el caso por no arreglable desde dentro; lo es para el apagado ordenado, que es
justamente el que se hace en mano desde el menú de encendido.

### Hecho

`ApagadoReceiver` nuevo, registrado **en código** por `BtServerService` (con
`targetSdk 28`, un receiver de `ACTION_SHUTDOWN` declarado en el manifest no recibe
nada: es un broadcast implícito fuera de la lista de excepciones de Android 8). Escucha
`ACTION_SHUTDOWN` y `ACTION_REBOOT`, y su `apagarTodasLasLuces()` es ahora el único
apagado de la app: lo usan también `BtServerService.onDestroy` y, como red de seguridad
del corte seco, `BootReceiver`.

- **Dos vetos antes de tocar nada.** El de `ModoNoche` ya existía. El nuevo es
  `LedSignals.apagando`: `refresh()` corre en **cada** cambio de estado de captura, y al
  apagar la unidad el sistema para las activities — sin el veto, ese `refresh()` volvía
  a poner el LED verde justo después de haberlo bajado. Lo quita `onCreate` del
  servicio, que es quien vuelve a pintar al arrancar.
- **`HardwareController.apagarTodo()`**: infrarrojo, LED, sensor de luz y filtro, en una
  sola llamada al shell (`writeNodes`). `ModoNoche.parar(apagarNodos = false)` cede la
  escritura para no repetirla.

### Medido en la unidad (YIMAO W1, 2026-09-21)

| | |
|---|---|
| Ensayo completo | IR encendido = **1441 lux**, tras el apagado = **0** |
| Coste total | 4113 ms → **2069 ms** |
| Infrarrojo / LED / sensor | 27 / 44 / 29 ms |
| **Motor del filtro IR-CUT** | **2070 ms** — la escritura espera a que la pieza acabe de moverse |

El filtro va **el último** de la lista por eso: las luces están apagadas en el primer
décimo de segundo aunque el sistema corte el apagado por la mitad, y el filtro no
alumbra (y `ModoNoche.arrancar()` lo vuelve a poner en cada encendido). Los tres
tiempos se registran en logcat en cada apagado: son el presupuesto, y el sistema da
~10 s para **todos** los receptores, no para el nuestro.

### Decisiones que conviene no volver a discutir

- **El ensayo `APAGAR_LUCES` no es un capricho.** `ACTION_SHUTDOWN` es un broadcast
  protegido: `adb shell` (uid 2000) se lleva un `SecurityException`, la unidad es build
  `user` sin root y `svc power reboot` no hace nada. Sin la acción de depuración, la
  única forma de probar el apagado es apagar de verdad y perder el cable. Va bajo
  `BuildConfig.DEBUG`, como la sonda de batería del PTT.
- **Para comprobarlo hay que reactivar el sensor de luz.** El apagado lo para, y con el
  sensor parado el nodo `lux` devuelve un valor rancio que cae 180 por lectura (1441,
  1261, 1081…) y parece un infrarrojo apagándose despacio. Costó un rato; está escrito
  en el KDoc de `ENSAYO_APAGADO`.
- **La escritura directa al nodo no cuela** desde la app: siempre cae al `sh -c`. Por
  eso agrupar las escrituras importa, aunque el grueso resultara ser el motor.
- **Sigue sin cubrirse el corte seco** (batería fuera, `force-stop`, crash): no hay
  broadcast que escuchar. Lo tapa `BootReceiver` en el siguiente encendido.

### Estado: PROBADO EN LA UNIDAD, INCLUIDO EL APAGADO REAL

Ensayo de apagado con la unidad grabando y los infrarrojos puestos: se apagan (1441 → 0
lux) y no vuelven a encenderse cuando después cambia el estado de captura. **Y el usuario
lo confirmó apagando la bodycam con el botón: se apagó del todo, sin luces.**
`assembleDebug` limpio e instalado en la unidad.

### Próximo paso

1. El menú de apagado sale girado 90°, como toda la pantalla del sistema: lo dibuja
   SystemUI y la app no lo puede rotar. Decidir si se quita `GLOBAL_ACTIONS` de las
   funciones del anclaje (ver `DeviceOwner.aplicarPoliticas`) y se apaga de otra forma,
   o se deja tumbado.
2. Apagar grabando deja el incidente sin cerrar. No se ha tocado: sellar el vídeo no
   cabe en los ~10 s del apagado. Si importa, es trabajo aparte.
3. Sigue sin comprobarse el giro del panel de `MainActivity`, que es de la sesión de la
   tarde.

---

## 2026-09-21 — Los infrarrojos no se apagaban, y la pantalla de inicio salía girada

### Por qué

Dos cosas vistas en la unidad por el usuario: una a oscuras, la otra al abrir la app.

**Las linternas IR.** Se encendían bien al grabar de noche, pero al parar seguían puestas.
No era un fallo de escritura del nodo: el modo noche ataba los LEDs a `camaraEnUso()`, que
es `isHoldingCamera || isStreaming`, y `isHoldingCamera` vale `state != IDLE` — es decir,
**el anillo armado cuenta como cámara en uso**. Parar una grabación vuelve a `ARMED`, no a
`IDLE`, y abrir la app arma el anillo para toda la guardia (`MainActivity.startService`).
A oscuras eso significa los LEDs encendidos desde que anochece hasta que alguien cierre la
app.

**La pantalla girada.** El panel de la unidad va montado girado, y el giro de −90° lo
aplicaba **solo** el overlay de `RecordingActivity`. `MainActivity` dibujaba el mismo
`ControlPanel` sin girar, así que al abrir la app el panel salía tumbado hasta que `arm()`
ponía la pantalla de grabación encima y tapaba el problema.

### Hecho

**Infrarrojos** — separado *medir* de *iluminar* en `ModoNoche.kt`:

```kotlin
/** Hay imagen que mejorar: anillo armado, grabando o emitiendo. */
private fun camaraEnUso(): Boolean =
    RecordingActivity.isHoldingCamera || LivestreamService.isStreaming

/** Hay imagen que iluminar: la que va a evidencia o al teléfono. */
private fun irHaceFalta(): Boolean =
    esDeNoche && (RecordingActivity.isRecording || LivestreamService.isStreaming)
```

- Todas las escrituras del nodo pasan por `aplicarIr()`, idempotente y sin orden, igual que
  `LedSignals.refresh()` con el LED de color. **Escribe siempre**, aunque crea que no cambia
  nada: el nodo es de solo escritura y lo tocan también los comandos `IR_ON`/`IR_OFF` que
  llegan del teléfono, así que lo que vale de verdad no se puede dar por sabido.
- `sincronizarIr()` es la entrada pública. Cuelga de `RecordingActivity.notifyStateChanged()`
  —por donde pasan **todos** los cambios de estado de captura— y de las dos transiciones de
  emisión de `LivestreamService`. Antes el apagado esperaba al siguiente ciclo del modo
  noche: hasta 20 s con las linternas puestas.
- `parar()` pone `parando = true` **lo primero de todo**. Antes no interrumpía al hilo, así
  que el `irOn` de un ciclo a medio correr pisaba al `irOff` del cierre del servicio y los
  LEDs se quedaban encendidos con el objeto ya parado y nadie que los bajara.
- El parpadeo de 800 ms para medir y el intervalo largo de 20 s solo se pagan si los LEDs
  están dando luz (`irEncendido`). Con el anillo armado y los LEDs apagados la lectura ya
  sale limpia, se mide cada 3 s, y al pulsar grabar el modo noche ya está decidido: el IR
  entra al instante en vez de tardar ~12 s en detectar la noche desde cero.

**Pantalla** — `Rotated` pasa de `private` a `internal` en `RecordingOverlay.kt`,
`MainActivity` envuelve su `setContent` con `Rotated(OVERLAY_ROTATION_DEGREES)` y queda
fijada a `landscape` en el manifest, como `RecordingActivity`.

### Decisiones que conviene no volver a discutir

- **Los LEDs siguen a la grabación; el filtro IR-CUT sigue al modo noche entero.** Quitar y
  poner el filtro mueve un motor, y hacerlo en cada arranque y parada de grabación sería un
  clic-clac constante. **El precio, y hay que validarlo con el cliente: el pre-roll de 20 s
  nocturno se graba con el filtro fuera pero SIN LEDs**, así que tiene menos luz que el resto
  del incidente. Decisión del usuario el 20-sep: es prioritario que las linternas no se
  queden encendidas.
- **El `landscape` de MainActivity no es cosmético.** Si las dos activities no parten de la
  misma orientación base, el mismo giro de −90° deja cada pantalla mirando a un lado. Con las
  dos en `landscape`, MainActivity queda geométricamente idéntica a RecordingActivity, que es
  la configuración que ya se lee bien en la unidad.
- **El valor del IR vive en sysfs, no en el proceso.** Si la app muere sin pasar por
  `onDestroy` (force-stop, kill por memoria, crash), los LEDs se quedan encendidos y solo los
  baja `BootReceiver` o el siguiente `ModoNoche.arrancar()`. Eso no tiene arreglo desde
  dentro de la app; es el motivo de que `arrancar()` empiece siempre poniendo modo día.
- **El comentario de `applyPreviewTransform` mentía.** Decía «el montaje físico añade otros
  45°: 135° en preview» y el código hace `+90f`. Manda el código: el preview se ve derecho en
  la unidad. Comentario corregido, código intacto.

### Estado: COMPILA Y GENERA APK, SIN PROBAR EN LA UNIDAD

`assembleDebug` limpio. **No había bodycam accesible por adb** en toda la sesión, así que ni
el apagado de las linternas ni el giro del panel se han visto funcionar.

Sesión del 20-sep. La hora va imputada al **21-sep a las 22:00** por indicación del usuario,
en `SEGUIMIENTO.md` (bloque `BC-9`) y en el libro de facturación (bloque `BC-11`, que es el
del modo noche del 18-sep — las dos numeraciones son independientes).

### Próximo paso

1. En la unidad y a oscuras: `adb logcat -s FalconNoche`, grabar, parar, y comprobar que las
   linternas se apagan en la misma parada y no 20 s después.
2. Comprobar que el panel se lee derecho **desde el primer segundo** al abrir la app. Si sale
   girado 180° en vez de derecho, es que la base de MainActivity ya era `landscape` y sobra
   uno de los dos cambios.
3. Decidir con el cliente si el pre-roll nocturno puede ir sin infrarrojos, o si hay que
   volver a encenderlos con el anillo armado asumiendo que duren toda la guardia.

---

## 2026-09-20 — Cancelar la subida de un incidente desde el teléfono

### Por qué

Una unidad estaba subiendo `INC_000032` (la grabación de la prueba de modo noche del 18-sep) una y
otra vez. No es un fallo: **la reanudación no se rinde nunca por diseño**. `resumePending()` se
llama al abrir la app y al arrancar la unidad, y reencola todo incidente sin recibo con
`delivered: true`; dentro de cada intento, `ChunkedUploader` aguanta 6 fallos con espera creciente
hasta 30 s. Para una evidencia real en una furgoneta sin cobertura es justo lo que queremos. Para
una prueba vieja o un destino mal configurado, es un bucle infinito que gasta batería y red.

Faltaba la puerta de salida.

### Hecho

- **`UploadCancel` (nuevo):** la marca de cancelación es un fichero `upload.cancelled` **dentro del
  directorio del incidente**, no una lista central: sobrevive a reinstalar la app y viaja con el
  incidente si alguien lo copia.
- **`ChunkedUploader.upload`** acepta `cancelado: () -> Boolean`. Se mira **entre bloques**, nunca
  dentro de un PATCH —partirlo dejaría al servidor con un offset que no responde a nada—, y también
  en rodajas de 500 ms durante la espera entre reintentos: de una tacada, cancelar durante el
  backoff largo tardaba hasta 30 s en notarse y desde el teléfono parecía que el botón no hacía nada.
- **`UploadService`:** `resumePending` salta los cancelados, `uploadIncidentChunked` sale de
  inmediato si ya lo estaba (el intent puede llevar rato en la cola del IntentService) y el aviso
  final distingue "cancelado" de "pendiente — se reanudará".
- **Protocolo BT:** `UPLOAD_LIST`, `UPLOAD_CANCEL:<id>` y `UPLOAD_RESUME:<id>`, con respuesta
  `UPLOADS:[{id,delivered,cancelled,pending}]`. `UPLOAD_RESUME` reencola en el momento, sin esperar
  al siguiente arranque: quien lo pide está mirando el teléfono ahora.
- **Atajo por adb** para desatascar una unidad en banco sin emparejar nada:
  `--es upload_cancel INC_000032` / `--es upload_resume INC_000032` a `MainActivity`.

### Lo que cancelar NO hace

**No borra el vídeo.** Corta la transferencia y saca el incidente de la cola de reintentos; el MP4,
el `.fev`, el manifiesto y la sesión de subida se quedan intactos. `UPLOAD_RESUME` lo devuelve a la
cola sin repetir un solo byte, porque el servidor conserva los bloques que ya recibió
(`UploadSessions`). Una bodycam en la que un botón hace desaparecer un vídeo no es defendible en
cadena de custodia; descartar de verdad, si algún día hace falta, será otra operación con su rastro.

### Pendiente

- **Falta la parte del teléfono.** Los tres comandos no los manda nadie todavía: hay que añadir en
  AeriaNexusPrototype la lista de subidas y los botones. Es un cambio del contrato entre las dos
  apps — pasarle el agente de coherencia.
- Sin probar en hardware (no había unidad conectada). Para confirmar el diagnóstico de INC_000032
  con la unidad delante: `adb logcat -s FalconUpload FalconChunk`,
  `adb shell cat /sdcard/FalconOne/incidents/INC_000032/upload.json` y `.../FalconOne/upload.conf`.

### Próximo paso

La lista de subidas en el móvil.

---

## 2026-09-20 — Modo kiosco: la app como device owner de la unidad (rama `dev_device_owner`)

### Por qué

El cliente pide "control total" de la bodycam, y sobre la mesa había tres caminos: kiosco con
device owner, pedir un firmware a medida al fabricante, o una ROM propia sobre AOSP. Se descarta
la ROM (haría falta el código del kernel y los componentes cerrados de Unisoc —cámara y módem—,
más desbloquear el bootloader, y complica defender la cadena de custodia) y el firmware a medida
queda como petición al fabricante, no como plan. **Device owner es lo único que podemos hacer
nosotros, con coste conocido y reversible sin borrar nada.**

### Hecho

- **`DeviceOwner` (nuevo):** todas las políticas en un sitio. Anclaje de pantalla (lock task) solo
  para nuestro paquete, barra de estado muerta, la app como lanzador
  (`addPersistentPreferredActivity` con `CATEGORY_HOME`), apps del fabricante escondidas
  (`com.wiite.camera`), y las restricciones de usuario: sin restablecimiento de fábrica, sin modo
  seguro, sin cambiar la hora, sin usuarios nuevos, sin ventanas superpuestas.
  Es idempotente y se llama en **cada arranque** de `MainActivity`: una unidad aprovisionada con
  una versión vieja recoge las políticas nuevas al actualizar la app, sin volver al cable.
- **`FalconDeviceAdmin` (nuevo):** el `DeviceAdminReceiver` al que apunta `dpm set-device-owner`.
  Sin lógica; solo registra en el log cuándo se activa y cuándo se pierde el rol.
- **`MainActivity`:** aplica políticas y ancla al crearse y al recuperar el foco; `singleTop` +
  `onNewIntent` para recibir las órdenes de mantenimiento con la app ya abierta.
- **`RecordingActivity`:** ancla también, junto a `goImmersive()`. Es la pantalla que el agente
  tiene delante casi todo el tiempo.
- **`tools/kiosco.sh` (nuevo):** aprovisionamiento y mantenimiento por adb —
  `estado`, `poner`, `on`/`off`, `politicas`, `hora`, `reboot`, `soltar`.

### Dos reglas que no se tocan

1. **`DISALLOW_DEBUGGING_FEATURES` no se pone nunca**, y `aplicarPoliticas` hace lo contrario:
   fuerza `ADB_ENABLED=1` por política y lo limpia si quedó puesto de una versión anterior.
   Con kiosco y sin adb, una app que no arranque deja la unidad muerta y solo la revive un borrado
   desde recovery. Por lo mismo se deja fuera `DISALLOW_INSTALL_APPS`: bloquearía `adb install`.
2. **Siempre hay salida.** `renunciar()` quita el rol **sin borrar nada** (`clearDeviceOwnerApp`),
   deshaciendo antes las restricciones y las apps escondidas, que si no se quedarían puestas sin
   nadie que pueda levantarlas. Se llega por adb incluso con el kiosco puesto: el anclaje bloquea
   las apps de terceros, no los intents a la nuestra.

### De regalo

- **Arranque automático.** Siendo el lanzador, la app abre sola al encender. Es lo que
  `BOOT_COMPLETED` no consigue en esta unidad (el firmware lo manda a la cola de background,
  verificado el 2026-08-26).
- **La hora.** `DevicePolicyManager.setTime` existe desde API 28, justo la de la W1:
  `tools/kiosco.sh hora` pone la del PC y quita las 6 h de desfase. Sin verificar si el firmware
  la repone al reiniciar.
- **El BACK del PTT.** Con la app anclada y siendo lanzador, el BACK que inyecta el firmware al
  mantener F2 no tiene a dónde ir. Falta comprobar si además deja de llegar a `RecordingActivity`.
- **La accesibilidad.** Ni un device owner puede encender un servicio de accesibilidad, así que
  sigue siendo cosa del aprovisionamiento: `kiosco.sh poner` lo activa con
  `settings put secure enabled_accessibility_services`, y las políticas dejan la lista de
  permitidos con la nuestra y nada más. Antes había que activarlo a mano en Ajustes, que en
  kiosco ya no se alcanza.

### La APK del fabricante, destripada

`MCP_NA20260109_276_ZXA_v286.apk` (146 MB), la que "reemplazó todo el interior del aparato".
**No reemplaza nada: es una app de usuario normal.**

- Paquete `com.smarteye.mcu`, `minSdk 21`, `targetSdk 29`.
- **Firmada con una clave de depuración**: `CN=Android Debug, OU=besovideo`. No es la clave de
  plataforma, así que no corre con permisos de sistema y los permisos privilegiados que pide
  (`READ_PRIVILEGED_PHONE_STATE`, `WRITE_MEDIA_STORAGE`, `MOUNT_UNMOUNT_FILESYSTEMS`) no se le
  conceden: Android los ignora en silencio.
- Declara `CATEGORY_HOME` (`com.smarteye.mcu.SplashActivity`) — **es un lanzador**, como el nuestro.
- Tiene receptor de administración (`com.smarteye.common.LockReceiver`), y en el dex solo aparecen
  `ADD_DEVICE_ADMIN`, `isAdminActive` y `lockNow`: eso es **device admin** (diálogo de
  consentimiento, sin cable), no device owner.
- **No usa** `startLockTask`, `setLockTaskPackages`, `setApplicationHidden`,
  `addPersistentPreferredActivity` ni `setStatusBarDisabled`. Comprobado sobre los tres dex.
- No declara servicio de accesibilidad: coge las teclas estando en primer plano y por
  `MEDIA_BUTTON`. Con la pantalla apagada no puede — nosotros sí.

O sea: la sensación de que se adueñó de la unidad es ser el lanzador por defecto + arrancar con el
sistema. El agente puede salirse, las apps del fabricante siguen ahí y el reset de fábrica no está
bloqueado.

### Decisión: el piloto va sin aprovisionamiento

Para el test con usuarios reales se usa el **modo piloto**, que es justo el nivel del fabricante:
la app como lanzador, sin device owner. Reversible, no toca cuentas y no puede dejar una unidad
inútil. El kiosco completo queda para las unidades que se entreguen a un cliente.

`tools/kiosco.sh piloto` hace la pasada por unidad —instalar, activar la accesibilidad, fijar el
lanzador con `cmd package set-home-activity` y abrir la app— y **recorre todas las unidades
conectadas**, para un despliegue con hub USB. `piloto-off` devuelve el lanzador del fabricante.

Sigue haciendo falta enchufar cada unidad una vez, porque alguien tiene que instalar la APK; lo que
desaparece es la ceremonia del rol, el requisito de no tener cuentas y el riesgo de dejarla tiesa.

Lo que el piloto **no** tiene, y conviene recordar al leer sus resultados: no se puede impedir que
el agente salga de la app, las apps del fabricante siguen compitiendo por la cámara, la hora sigue
6 h adelantada (`setTime` exige el rol) y los permisos hay que concederlos a mano en la pantalla
de 3 cm.

### Pendiente

- **Nada de esto se ha probado en la unidad: no había aparato conectado.** Compila y el APK sale.
  Prueba del piloto: `kiosco.sh piloto` → reiniciar y ver que arranca en FalconOne → comprobar que
  las teclas responden con la pantalla apagada (la accesibilidad quedó activada).
- Prueba del kiosco, en **una sola unidad**: `kiosco.sh estado` → `poner` → comprobar que se ancla,
  que el botón de inicio no saca de la app y que `adb` sigue vivo → reiniciar y ver que arranca
  sola → `kiosco.sh soltar` y confirmar que la unidad vuelve a la normalidad sin perder nada.
- El rol se rechaza si la unidad tiene **alguna cuenta configurada**; el script lo comprueba antes.
- Las órdenes van como extras de un intent a `MainActivity`, que está exportada: hoy los podría
  mandar cualquier app instalada. En kiosco no hay forma de instalar ni ejecutar otra app, pero no
  es autorización de verdad. **TODO:** moverlos al canal Bluetooth con el teléfono emparejado, que
  ya va autenticado con el certificado de la unidad.
- Ampliar `APPS_DEL_FABRICANTE` mirando `pm list packages` en la unidad — con cuidado: esconder un
  paquete de sistema equivocado deja la unidad sin llamadas.

### Próximo paso

Probar el modo piloto en una unidad y, si va, hacer la pasada del despliegue.

---

## 2026-09-18 — Modo noche automático: infrarrojo, filtro IR-CUT y blanco y negro

### Por qué (petición del usuario)

Le comentaron que la unidad "tenía grabación o sensor infrarrojo". Se miró por adb en la W1 y en
las apps del fabricante: el hardware estaba entero y **sin usar**. LEDs IR (`…/2-0064/ocp_regs`),
filtro IR-CUT motorizado (`wiite_con_ctrl/motor_enable`) y sensor de luz y proximidad ALPS
(`input0/driver/lux`, ~175 lux en interior), todos con permisos `rw-rw-rw-`. `IR_ON`/`IR_OFF`
existían por Bluetooth, pero el teléfono nunca los manda; el motor y el sensor no los llamaba
nadie. `com.wiite.camera` solo tiene una "escena nocturna" por software.

### Hecho

- **`ModoNoche` (nuevo):**
  - Hilo propio; lo arranca y lo para `BtServerService` (sustituye al `irOff()` suelto de antes).
  - **Solo con la cámara en uso** (anillo armado, grabando o SOS). Con la cámara parada vuelve a
    día y apaga el sensor, para no gastar batería con los IR en un cajón.
  - Histéresis: noche con **<10 lux en 3 lecturas** (cada 3 s); día con **>40 lux en 2 medidas**.
    Solo escribe en los cambios, así que no pisa un `IR_ON`/`IR_OFF` manual en cada lectura.
  - **De noche mide con el IR apagado** 0,8 s cada 20 s (ver abajo).
  - Avisa a la cámara con `alCambiar`.
- **`HardwareController`: el motor estaba documentado al revés.** Medido con fotogramas del visor
  (`/preview`): **`0` = filtro puesto (día)** y **`1` = filtro quitado** (imagen magenta en color).
  Renombrado a `filtroIrPuesto()` / `filtroIrQuitado()`, en vez de `motorForward`/`motorReverse`.
- **`RecordingActivity`:** guarda la petición de captura y la relanza con
  `CONTROL_EFFECT_MODE_MONO` de noche y `OFF` de día, sin rehacer la sesión (no corta el segmento
  del anillo). La W1 ofrece el efecto (`availableEffects [0 1 2 3 4 8]`); si otra cámara no lo
  ofreciera, se avisa en el log y se graba en color.
- **`MonocromoSos` (nuevo) + `LivestreamService`:** en el SOS la cámara la abre Agora, y la 4.3.0 no
  trae filtro por LUT. Un `IVideoFrameObserver` en lectura-escritura, I420, `POST_CAPTURER`, pone
  los planos U y V a 128 cuando es de noche. Se registra en `ponerSosEnElAire`, antes de `enableVideo`.

### El sensor ve el infrarrojo de sus propios LEDs

En la segunda prueba, a oscuras, el modo entraba y salía cada 11 s: **con el IR encendido el
sensor marca ~470 lux en plena oscuridad**, más que una habitación iluminada (175-257). Ningún
umbral lo separa. Midiendo apagado y encendido cada 50 ms, **el sensor promedia ~0,7 s** (de 463
a 0 en ~0,67 s). Por eso, de noche, cada 20 s se apaga el IR 0,8 s, se lee y se vuelve a encender.
El precio es un parpadeo oscuro breve cada 20 s en el vídeo nocturno y 20-40 s para volver a día.

### Verificado en la unidad

- Prueba 1 (sensor tapado con la mano): dos ciclos noche-día en el log y en el vídeo
  (`INC_000030`). Salía magenta: de ahí el monocromo.
- Prueba 2 (habitación a oscuras, `INC_000032`, 132 s): **blanco y negro con IR** durante toda la
  oscuridad y estable, sin bucle; parpadeos de medida cada ~20 s; vuelta a color ~39 s después de
  encender la luz.

### Pendiente

- **Probar el SOS en monocromo** (`MonocromoSos` compila y está instalado, sin probar):
  a oscuras y con la cámara armada, esperar el clic del filtro; pulsar SOS (F3); en el teléfono,
  el directo debe verse en blanco y negro; encender la luz y esperar ~45 s (vuelve a color);
  cortar el SOS y buscar en el log `no se pudo pasar el SOS a monocromo`.
- Tras cada medida hay ~1 s de imagen quemada al volver el IR (la exposición se adaptó a la
  oscuridad). Se podría suavizar con `AE_LOCK` durante la medida.
- Al volver a día hay ~0,5 s negros (13 fotogramas): parece el movimiento físico del filtro.
- Los umbrales (10 / 40 lux) son de partida; cada cambio deja sus lux en `adb logcat -s FalconNoche`.
- El búfer de log de la W1 es de 256 KB y Agora lo llena en minutos: leerlo justo después de probar.

### Próximo paso

La prueba del SOS en monocromo.

---

## 2026-09-15 — La unidad escucha el canal todo el tiempo (punto 1 del PTT hacia la bodycam)

### Por qué

Primer paso del PTT del teléfono sonando en la W1: la unidad tiene que estar dentro del
canal para oír a nadie. Hasta hoy solo entraba mientras emitía (SOS o su propio PTT), con
`autoSubscribeAudio = false`, y salía con `RtcEngine.destroy()`.

### Hecho

- **`LivestreamService`**: un solo motor, creado al arrancar y destruido solo al cerrar el
  servicio (`escuchar()` / `salirDelCanal()`).
  - Entra como **audiencia**, con `enableLocalAudio(false)` antes del join,
    `autoSubscribeAudio = true` y salida por el altavoz. Es lo que midió la sonda.
  - **El SOS y el PTT ya no entran ni salen:** suben a broadcaster con
    `updateChannelMediaOptions` y bajan a audiencia al terminar. Solo `aplicarPublicacion()`
    decide el rol, a partir de `isStreaming` y del micro.
  - El PTT abre y cierra el micro con `enableLocalAudio(true/false)`. Antes usaba
    `enableAudio/disableAudio`, que ahora cortaría también la escucha.
  - Desaparecen `openPttSession`, `closePttSession` y `upgradePttSessionToVideo`: sin
    sesiones propias no hay nada que ascender.
  - **SOS sin red:** queda pedido (`sosActivo`) y sale al volver a entrar al canal. Los
    tres botones de SOS (F3, panel y buffer) miran `sosActivo` para poder cortarlo mientras
    espera.
  - **Conexión perdida** (`CONNECTION_STATE_FAILED`): reentra cada 10 s. Si el PTT estaba
    abierto, se cierra y se avisa, porque ya no llega a nadie. Los cortes de red normales
    los recupera Agora solo.
- **`BtServerService`**: llama a `escuchar()` en `onCreate` y a `salirDelCanal()` en
  `onDestroy`.
- **`SondaEscuchaPtt`**: deja de tener motor propio, que chocaría con el compartido. Solo
  mide la batería, sacando a la unidad del canal y volviéndola a meter.

**Los teléfonos no notan el cambio:** la audiencia no les llega por `onUserJoined`, así que
siguen viendo a la unidad solo cuando emite.

### Estado: VERIFICADO EN LA W1 (sin teléfono)

- Al arrancar: `Joined falcon_group_channel uid=45182 en 318 ms (escuchando)`.
- **El micro sigue siendo del anillo:** en `audio_flinger` hay una sola pista de entrada (8 kHz,
  sin silenciar), creada antes de que Agora entrase.
- **PTT de la unidad** (broadcast 132 ×2): corta el anillo, captura sin que salte el
  vigilante, cierra y rearma el anillo al primer intento. Al acabar, otra vez una sola pista.
- **SOS** (broadcast 133 ×2): `SOS en el aire`, Agora abre la cámara y el codificador; al
  cortarlo `Livestream stopped (sigue escuchando: true)`, anillo rearmado y cámara devuelta.
  Tras el SOS entra al canal el uid 73777, que coincide con el aviso al backend.
- La unidad recibió eventos de audio de dos uids de teléfono que había en el canal
  (1940146813 y 1974208822), cuyo audio alternaba entre publicado y silenciado cada pocos
  segundos.

**PTT del Samsung → W1 (VERIFICADO):** con el PTT mantenido 8 s, la W1 registra
`Audio de 250828848: estado 1 → 2` (DECODING) y al soltar pasa a `estado 0 motivo 5`.
Mientras suena, la pista del anillo sigue siendo la única entrada y no está silenciada, y
Agora reproduce por una pista de salida a 48 kHz.

**Trampa encontrada en la prueba, del lado de Nexus:** los primeros intentos no llegaban
porque **el Samsung llevaba fuera del canal desde la 01:44**. Perdió la red a la 01:24,
Agora reintentó 20 min y dio `onConnectionFailure` (estado 5, motivo 4). Nexus no vuelve a
entrar y **sigue mostrando ONLINE**: el agente pulsa, oye sus tonos, ve ON AIR y no le oye
nadie. Se vio en `agoraapi.log` del teléfono, que va sin cifrar, al contrario que
`agorasdk.log`. Con la app reiniciada entró como 250828848 y funcionó. **Sin arreglar en
Nexus:** hace falta la misma reentrada que tiene hoy la unidad.

**Sin verificar:**
- Que la voz se oiga bien por el altavoz en esta prueba: el log confirma que se decodificó,
  pero falta que lo confirme alguien que estuviera escuchando.
- PTT del teléfono con un incidente grabando, y después de un SOS de la unidad. La sospecha
  de "no oye tras el SOS" se explica por la trampa de arriba.
- Un corte de red real y el `CONNECTION_STATE_FAILED` en la unidad.
- La batería.

### Próximo paso

- Nexus: volver a entrar al canal tras `CONNECTION_STATE_FAILED` y no pintar ONLINE sin
  estar dentro.
- Probar el PTT del teléfono con la W1 grabando un incidente y después de un SOS.
- **Punto 2:** que suene solo el PTT y no cualquier audio del canal. Hoy la unidad reproduce
  todo lo que se publique, y los dos uids que se vieron publicando y silenciando serían
  ruido.

---

## 2026-09-14 — La unidad se deja encontrar 5 minutos al arrancar

### Por qué

Nexus ya no lleva la MAC de la W1 metida al compilar: el agente busca su bodycam desde la
app. Pero la W1 está por defecto en `SCAN_MODE_CONNECTABLE`: acepta a quien ya sabe su
MAC y **no aparece en una búsqueda**. Un teléfono nuevo, como el del manager, no la
encontraba nunca.

### Hecho

- **`VisibilidadBluetooth.kt`** (nuevo): pone `SCAN_MODE_CONNECTABLE_DISCOVERABLE` durante
  300 s con el método oculto `BluetoothAdapter.setScanMode(int, int)`, por reflexión. La
  vía pública (`ACTION_REQUEST_DISCOVERABLE`) saca un diálogo del sistema que habría que
  aceptar en la pantalla de la unidad, y el panel se opera a ciegas.
- Se llama desde `BtServerService.onStartCommand`, **solo al arrancar el servidor** (se
  enciende la unidad o se abre la app). El tiempo es limitado a propósito: una unidad
  policial anunciándose todo el día se podría seguir por la calle.
- **La duración que se pasa a `setScanMode` no se cumple.** La pila la anota
  (`Discoverable Timeout:300`) pero en Android 9 el temporizador lo lleva la app de
  Ajustes: medido, la W1 seguía visible a los 8 minutos. La propia clase la vuelve a
  `SCAN_MODE_CONNECTABLE` con un `postDelayed`. Límite conocido: si el proceso muere
  dentro de esos 5 minutos, la unidad sigue visible hasta el siguiente arranque.

### Estado: VERIFICADO EN LA W1

- `setScanMode` devuelve true; la pila BT registra `Discoverable Timeout:300` y `Scan Mode:23`.
  El firmware no aplica las restricciones de API oculta (hasta la *dark greylist* enlaza).
- El Samsung, **desemparejado**, encuentra DSJ-ZXAN9A1 y conecta.
- Se oculta sola a los 5 minutos **con la pantalla apagada** (`Modo de escaneo 21: true`,
  vuelta a `SCAN_MODE_CONNECTABLE`). El temporizador corre porque el servicio tiene el
  `PARTIAL_WAKE_LOCK` `FalconOne::BtServer`: si algún día se quita, este `postDelayed`
  dejaría de contar en reposo.

### Cada unidad con su uid de Agora

Hasta hoy todas entraban como `9001`: dos a la vez se echaban del canal, y el teléfono no
distinguía su bodycam de la de otro agente (silenciaba el SOS ajeno).

- **`BodycamIdentity.uidAgora`**: `10000 + sufijo hexadecimal del BWC`. Esta W1
  (`BWC-896E`) entra como **45182**. No es un segundo identificador: si las identidades son
  distintas, los números también. Rango 10000-75535, por debajo del grabador en la nube
  (90000-99999). Si el sufijo no tiene formato hexadecimal de 4 cifras, se reparte por
  hash y se registra un error.
- Lo usan los dos `joinChannel` de `LivestreamService`, el `stream_uid` del STATUS
  (`Rsp.status` pierde sus valores por defecto y recibe el uid) y `SosNotifier`, que además
  manda `bwc_id` al backend.
- Actualizado el contrato 5 de `.claude/agents/coherencia-bodycam-movil.md`.

**Verificado:** `Joined falcon_group_channel uid=45182`; SOS, PTT y visor funcionan contra
el Samsung con el Nexus nuevo (detalle en su DEVLOG). Un Nexus antiguo **no** reconoce este
uid: hay que actualizar las dos apps juntas.

### Medición: la unidad escuchando el canal mientras graba

**`SondaEscuchaPtt.kt`**, solo en debug. Se registra en `BtServerService` bajo
`BuildConfig.DEBUG` y se maneja por broadcast:

    adb shell am broadcast -a com.falconone.bodycamserver.SONDA_PTT --es orden escuchar|parar|bateria

Entra en el canal como **audiencia**, con `enableLocalAudio(false)` antes del join,
`autoSubscribeAudio = true` y salida por el altavoz. **No se puede usar a la vez que el SOS
o el PTT**: Agora admite un solo motor por proceso, y el `RtcEngine.destroy()` de
`LivestreamService` se llevaría también el de la sonda.

**Resultado (VERIFICADO):**
- En `dumpsys media.audio_flinger`, **la única entrada sigue siendo la del anillo**
  (sesión 281, `Sil n`), antes, durante y después de escuchar. Agora no abre el micro.
- El modo de audio sigue en NORMAL y la entrada tarda 293 ms.
- PTT del Samsung desde otra habitación, 05:34:05-27 (hora de la W1):
  - Agora lo reproduce, con volumen hasta 168.
  - El usuario lo oye bien por el altavoz.
  - En los segmentos del anillo queda grabado a -11/-20 dB, y vuelve a -54 dB al acabar.
- Salir del canal no tocó el anillo, al contrario que el incidente del 08-sep: aquella vez
  Agora sí capturaba.
- Para analizar se copiaron los segmentos con un bucle por adb que vuelve a copiar si cambia
  el tamaño. Copiando solo una vez, uno de cada tres salía ilegible: se copiaba mientras
  `MediaRecorder` cerraba el fichero. El análisis se hizo con PyAV y numpy en el PC.

**Sin medir:**
- La batería: la medición de 20 min se lanzó, pero se aparcó sin analizar. CSV en
  `Android/data/com.falconone.bodycamserver/files/sonda_ptt_bateria.csv`.
- La latencia de extremo a extremo.

**Hallazgo lateral, sin tocar:** el audio de la evidencia va a **8.000 Hz mono**. `buildRecorder` no
llama a `setAudioSamplingRate` ni a `setAudioEncodingBitRate`, y `MediaRecorder` cae en su
valor por defecto. Para evidencia policial conviene subirlo (44,1 o 48 kHz), pero afecta
al tamaño de los segmentos y hay que medirlo.

### Próximo paso

- **PTT del teléfono sonando en la unidad**: requisitos cerrados el 14-sep y la medición clave
  sale bien. Construirlo, con un motor de Agora compartido entre la escucha, el SOS y el PTT
  de la unidad.
- Decidir la frecuencia de audio de la evidencia (ver arriba).

---

## 2026-09-11 — Original a 1080p sin recodificar, proxy de 720p/15 y aviso del SOS al backend

### Por qué

Petición del manager: dos vídeos, el original sin comprimir y una copia ligera que el
backend pasa por un LLM. Además, el SOS lo graba el backend con Agora Cloud Recording,
porque mientras emite la unidad no puede grabar. El contrato está en
`docs/BACKEND-PROXY-AND-SOS.md` del repo de Nexus.

### Hecho

- **`RecordingProfile.kt`** (nuevo): 1080p si la cámara lo ofrece al grabador, y si no
  720p. La W1 da **1920x1088**, no 1920x1080; se acepta tal cual, porque recortar
  obligaría a recodificar. 8 Mbps. `EvidenceStore.segmentBytes(bitrate)` sustituye a los
  8 MB fijos, para que cada segmento siga durando unos 15 s.
- **El original ya no se recodifica.** Hasta hoy `VideoStamper` quemaba el rótulo en la
  evidencia, que salía como segunda generación. Ahora `IncidentAssembler` solo hace
  remux, y con un único segmento el fichero es el que escribió la cámara.
- **`IncidentProxy.kt`** (nuevo) + `VideoStamper.makeProxy`: 720 de lado corto
  (múltiplo de 16), 15 fps con `FrameDropper` por calendario, 1,5 Mbps y **el rótulo
  solo aquí**. Va en `incidents/<id>/proxy/` para que ni el manifest, ni el servidor
  HTTP, ni la subida lo tomen por un segmento. Bloque `proxy` en el manifest.
- **`UploadService`**: manifest, proxy y original, en ese orden. El proxy se borra al
  entregarse, y se reintenta aunque el original ya haya llegado.
- **`SosNotifier.kt`** (nuevo) + `api_url` en `upload.conf`: start, latido cada 10 s y
  stop, desde `LivestreamService`. Una sesión solo de PTT no avisa.

### Estado: VERIFICADO EN LA W1 contra los stubs

- INC_000016 e INC_000017: el proxy llegó antes que el original, con el hash verificado,
  y se borró de la unidad. `proxy_of` coincide con el sha256 del MP4 que hay en la
  unidad: **lo subido es lo que escribió la cámara**.
- Proxy de 1264x720 a 14,9 fps: unos 9 MB frente a 39 MB del original, hecho más rápido
  que el tiempo real.
- SOS: start, tres latidos y stop, con uid 9001 y `source: bodycam`.

### Dos cosas medidas que conviene no volver a discutir

- **La W1 graba a unos 24-25 fps a cualquier resolución.** Su grabación a 720p del
  08-sep ya daba 23,9. Fijar la exposición automática a [30,30] solo la subió a 24,9, y se
  revirtió: no había mejora demostrada y sí un probable coste con poca luz. No es algo
  que haya causado el cambio a 1080p.
- **Por eso el `FrameDropper` va por calendario.** La primera versión contaba desde el
  último frame guardado y, con 24 fps de entrada, se quedaba uno de cada dos: el proxy
  salía a 12 fps.

### Próximo paso

Nada commiteado. El rótulo no se ha vuelto a mirar a ojo en el proxy: su código no
cambia, pero ahora se dibuja sobre 720 líneas (texto de unos 30 px).

---

## 2026-09-09 — El PTT suena: la unidad deja de transmitir en silencio

### Hecho

`PttTones.kt` (nuevo). Cinco tonos sintetizados en PCM con `AudioTrack` — no
`ToneGenerator`, cuyos tonos son de telefonía (DTMF y supervisión) y no permiten la
subida y la bajada que hacen reconocible el par abrir/cerrar.

| tono | forma | significado |
|---|---|---|
| `abrir()` | subida 880 → 1320 Hz | tu micrófono está abierto |
| `cerrar()` | bajada 1320 → 880 Hz | tu micrófono se ha cerrado |
| `denegado()` | doble 300 Hz | NO se abrió: nadie te oye |
| `entra()` | 1568 Hz suelto, más bajo | otro ha abierto el canal |
| `sale()` | 1046 Hz suelto, más bajo | el otro ha soltado |

Suena en los seis puntos donde el estado del PTT cambia de verdad
(`LivestreamService`, más el descarte por falta de WiFi en `BtServerService`):
conmutación con el canal ya abierto, apertura de la sesión solo-audio, incidente en
curso que se queda el micrófono, anillo que no lo suelta en 3 s, canal que no abre, y
la caída por captura no confirmada. Ese último es el que importaba: es el fallo del
2026-09-08, en el que el agente hablaba creyendo que le oían.

### Decisiones que conviene no volver a discutir

- **Por qué hacía falta.** El PTT de la unidad es un conmutador (el firmware solo avisa
  al soltar el botón) y su pantalla de 3 cm no se ve con el equipo puesto. Sin sonido,
  el agente no tiene ninguna forma de saber si le están oyendo.
- **Dos notas son tuyas, una nota es de otro.** Si el que recibe oyese la misma subida
  que el que transmite, confundiría "estoy al aire" con "hay alguien al aire".
- **El tono de abrir va ANTES de publicar el micro y el de cerrar DESPUÉS de apagarlo**,
  para que el pitido se quede en la unidad y no viaje por el canal.
- **Un tono no puede mentir.** Cada fallo suena `denegado()`, nunca `cerrar()`: decirle
  al agente que ha soltado cuando lo que ha pasado es que nunca llegó a abrir sería
  justo el error que esto viene a corregir.
- **`USAGE_ALARM`** y no sonificación: en la unidad los volúmenes de multimedia y
  notificación vienen a cero de fábrica y el pitido no se oiría. El volumen real se fija
  en la propia onda (`AMPLITUD`), así que si en campo resulta fuerte se baja ahí.
- **La unidad NO suena al recibir, y no es un olvido.** Entra al canal con
  `autoSubscribeAudio = false` y no oye a nadie: es una cámara, no una radio; el agente
  que la lleva escucha por su teléfono. `entra()` y `sale()` existen igualmente en esta
  copia para que las dos no divorcien, y por si algún día se decide que la unidad
  reproduzca por su altavoz — sería un cambio de producto, no una corrección.

### Lo que hay que respetar al tocarlo

`PttTones` está **duplicado** en las dos apps, como `EvidenceCrypto`/`EvidenceKeys`. El
agente que lleva la bodycam en el pecho y el teléfono en la mano oye las dos, así que
**cambiar una frecuencia o una duración aquí obliga a cambiarla igual en
AeriaNexusPrototype**. No lo caza el compilador: los repos son independientes. Lo único
que difiere a propósito es el `AudioAttributes` (ver arriba). Todavía no está entre los
siete puntos que vigila el agente de coherencia.

### Estado: COMPILA, SIN VERIFICAR EN LA UNIDAD

`compileDebugKotlin` limpio. **Ningún tono se ha oído**: no había unidad accesible por
adb en toda la sesión.

### Próximo paso

1. Oírlos en la unidad. `adb logcat -s FalconLive:D FalconTone:W`; si aparece "No se
   pudo emitir el tono del PTT", el altavoz no acepta `USAGE_ALARM` y hay que probar
   `USAGE_ASSISTANCE_SONIFICATION`.
2. Comprobar en el móvil que el pitido de apertura no se cuela en la transmisión (el
   cancelador de eco de Agora debería comérselo).
3. Decidir si el agente de coherencia pasa a vigilar también que los dos `PttTones`
   sigan cuadrando.

---

## 2026-12-07 (5) — Login de la W1 (TOR 124/150): paso 1

- Nexus avisa de que el usuario aprobó el plan de PIN más código; se puede programar con la exigencia apagada.
- Nombres propuestos al móvil:
  - LOGIN_START / LOGIN_SHOWN / LOGIN_NOT_NEEDED / LOGIN_CODE / LOGIN_OK / LOGIN_FAIL / LOGOUT / LOGIN_EXPIRED;
  - "login" y "login_s" en STATUS;
  - ERROR:login_required;
  - 401 en el 8080.
- Falta que el móvil conteste antes de escribir transport.md §4.5.
- Rama pendiente de decidir: main va atrasada (d4a4709); se propone dev_login_w1 desde dev_production_noAIyet.
- Contrato acordado con el móvil y Nexus y escrito en aeria-contracts: transport.md §4.5 y CHANGELOG (8).
  - Rama dev_login_w1.
  - STATUS completo antes del login.
  - Otro teléfono sustituye la sesión.
  - Sin campo nuevo en el manifest.

## 2026-12-07 (6) — Login de la W1 programado (rama dev_login_w1, exigencia APAGADA)

- Rama `dev_login_w1`, sacada de dev_production_noAIyet (b2c9152). Su primer commit es la cuenta atrás de la post-grabación (b1214f4), que no estaba commiteada en dev_production_noAIyet.
- `SesionLogin.kt` (nuevo):
  - código de 6 dígitos (SecureRandom), 60 s, 3 intentos, comparación en tiempo constante;
  - sesión de 12 h con reloj monótono, en memoria (se pierde al reiniciar);
  - otro teléfono que acierta su código sustituye la sesión;
  - el primer BIND tras el login fija el agente;
  - `EXIGIDO = false`.
- BT (`BtServerService`):
  - LOGIN_START, LOGIN_CODE y LOGOUT;
  - con exigencia, antes del login solo AUTH_*, LOGIN_*, BIND/UNBIND, STATUS y PING (en mayúsculas o minúsculas);
  - BIND de otro agente → `BIND_FAIL:login_required`;
  - UNBIND_OK y LOGOUT cierran solo la sesión de ese teléfono;
  - `LOGIN_EXPIRED` en el chequeo de cada 30 s;
  - STATUS con `login` y `login_s` (solo v2).
- Pantalla: el panel de control (MainActivity y ARMED en RecordingActivity) pinta «LOGIN / 482 913» en lugar del estado y quita la capa de reposo. La barra de SOS sigue, y la pregunta «¿Enviar?» y los avisos lo tapan.
  - LIMITACIÓN: mientras se graba (sin panel) el código no se ve.
- 8080: 401 `login_required` sin sesión, solo con la exigencia.
- Manifest: sin cambios (sin login = UNASSIGNED + officer_user_id null).
- Tests: SesionLoginTest (13). 188 en total, 0 fallos; assembleDebug OK. SIN INSTALAR.
- Aparte: contestado a Nexus sobre TOR 145. La W1 ya usa la evidence_key de trust-anchors y nada supone RSA-2048.
- Corregida la limitación (aviso del móvil): mientras graba, el código sale en la capa de grabación bajo el contador y la placa del agente («LOGIN 482 913»). La pregunta y los avisos lo tapan. 188 tests OK.

## 2026-12-07 (7) — Tanda «avanzar sin aparato»: TOR 128 analizado

- TOR 128: la W1 no puede instalarse un APK sola.
  - No es de sistema ni device owner; INSTALL_PACKAGES no se nos concede.
  - Vías: device owner (silenciosa, rol por USB) o REQUEST_INSTALL_PACKAGES con confirmación en pantalla.
  - Riesgo: la firma tiene que ser la misma que la instalada (hoy, la debug), y cambiarla obliga a desinstalar y perder la identidad.
- Filas 21/23/169/172: programadas, a falta de prueba. 4 y 9: hardware.

## 2026-12-07 (8) — TOR 128 (actualizaciones) y health nuevo (TOR 110/114), rama dev_login_w1

- `ActualizacionApp.kt` (nuevo), siguiendo app-updates.md:
  - pide el anuncio junto a trust-anchors (tras emparejar y a diario) y descarga a la caché;
  - comprueba sha256, paquete, versionCode y firmante;
  - ofrece la instalación con PackageInstaller, que necesita la confirmación del agente en pantalla;
  - no instala con grabación, post-grabación, SOS, directo, PTT ni con batería ≤30 % sin cargar, y si espera reintenta cada 10 min.
  - Manifest: REQUEST_INSTALL_PACKAGES y el receptor del resultado.
  - REQUISITO en la W1: «instalar apps desconocidas» (`appops set com.falconone.bodycamserver REQUEST_INSTALL_PACKAGES allow`).
- `FallosGrabacion.kt` (nuevo), `health.recording_errors` {count, last_reason, last_at}:
  - cuenta los fallos de cámara o grabador durante una grabación y el disco lleno;
  - cuenta como `interrupted` el incidente que quedó abierto al apagarse (se ve al arrancar).
- health: app_version, app_version_code, model, android_version, recording_errors y app_update.
- Contratos: presence.md «Bodycam health», app-updates.md §5 y CHANGELOG (11).
- 193 tests, 0 fallos; assembleDebug OK. SIN INSTALAR.

## 2026-12-08 — Revisión del manual del agente (TOR 258), parte W1

- Encargo de Nexus: revisar aeria-nexus/docs/manuals/officer-manual.md contra la app. Enviada la lista de correcciones, sin programar. Lo principal:
  - la W1 se conecta solo por Bluetooth (no Wi-Fi Direct) y sube ella misma su vídeo;
  - BAT solo sale grabando;
  - la cuenta atrás «STOP IN» y «Send to the server?» salen en la pantalla de la W1; sin respuesta en 30 s cuenta como No;
  - estados de pantalla NO NETWORK, PAUSED, LOW BATT, UPLOAD PENDING y UPLOAD REJECTED;
  - el SOS de la W1 es un conmutador y cierra la grabación en curso;
  - el PTT de la W1 no funciona mientras graba;
  - la pre-grabación es de hasta 30 s (20 s en la build instalada);
  - tras reiniciar la W1 hay que abrir la app y repetir el login.

## 2026-12-08 (2) — Visor remoto en directo y sin post-grabación (rama dev_visor_postroll)

Encargo del usuario vía aeria-nexus-fd, tras probar con los aparatos.

- **Visor con imagen fija.** Causa probable (leída en el código, sin logs del momento):
  - el monitor de /preview/stream copiaba el TextureView de RecordingActivity (`getBitmap` cada 250 ms);
  - con la W1 en ARMED, que es casi siempre, la pantalla se duerme de verdad, o la activity queda tapada, y el TextureView ya no se repinta: el teléfono recibe siempre la misma imagen.
  - Arreglo: mientras alguien lee /preview/stream (`pideVisor`, 2 s de gracia), VistaPreviaGl lee la cámara desde la GPU, que recibe fotogramas aunque la pantalla esté apagada, y se codifica un JPEG 640 de ancho cada 100 ms (~10 fps) en un hilo aparte, descartando si va atrasado. El stream manda cada 100 ms (antes 150).
  - Si la GPU falla, sigue la copia del TextureView como respaldo.
  - Orientación: `VISOR_GIRO_EXTRA = 180` sobre el sensor, deducido del giro del directo. SIN VERIFICAR: si sale girada, se cambia ese número.
- **Post-grabación a 0** (decisión del usuario): `POST_ROLL_MILLIS = 0L`; parar sella en el acto y «Send to the server?» sale enseguida.
  - La constante y el mecanismo se quedan por la TOR 91.
  - El manifest da `post_record_s: 0`.
  - STATUS: `post_roll_s` no aparece (solo va con valor mayor que 0, transport.md §4.4).
  - Grabar justo después: en los primeros 1,5 s se ignora (rebote); después contesta «No» a la pregunta del anterior, que se queda en la W1 y se puede enviar luego desde el teléfono, y abre un INC nuevo con la pre-grabación que haya desde el sellado.
- Tests: VisorYPostrollTest más el ajuste de DecisionesTor7DicTest. 197 tests, 0 fallos; assembleDebug OK. SIN INSTALAR.

## 2026-12-09 — Visor probado: se mueve, sale girado y lo corrige el móvil

- El usuario lo probó: el visor ya se mueve. Sale girado; lo rota el MÓVIL 90° a la derecha al pintarlo.
- La W1 NO cambia sus fotogramas (`VISOR_GIRO_EXTRA = 180` se queda; solo se cambia el comentario a «no tocar»). Mismo criterio que el directo en el panel del 1-dic.

## 2026-12-09 (2) — Login en la W1 sin teléfono: placa y PIN de bodycam (transport.md §4.6)

Encargo del usuario vía aeria-nexus-fd. Rama `dev_login_sin_telefono`, sacada de dev_visor_postroll.

- `SesionW1.kt`:
  - `POST iam/challenge` (BODYCAM_LOGIN, BWC-xxxx) y firma de los 32 bytes con la clave del certificado de la unidad;
  - `POST iam/bodycam/session` con placa, PIN y app_version; un 401 sin code se repite una vez con reto nuevo;
  - 12 h con reloj monótono; token solo en memoria (se pierde al reiniciar);
  - textos de error de la tabla de §4.6.
- Con sesión:
  - `AgenteDeServicio` cae en el agente propio cuando no hay atadura del teléfono, así que el manifest lleva officer_* del profile, officer_user_id y binding_id WLOGIN-…;
  - `UploadConfig` sube con el token propio si el teléfono no ha prestado uno;
  - un rechazo 401/403 de la subida cierra la sesión.
- BIND de otro agente → logout de la sesión propia antes de §4.5; mismo agente → se conserva.
- `LoginActivity.kt`:
  - teclado 3×4 a pantalla completa (placa → PIN en puntos, ⌫ y OK);
  - con sesión: nombre, rango y placa, «Sign out» y «Back»;
  - se cierra sola si empieza una grabación o sale «Send to the server?», y tras 60 s sin tocar.
  - Teclas de ~60×38 dp: en una pantalla de ~190 dp, 12 teclas de 64 dp no caben.
- Panel (MainActivity y ARMED): «SIGN IN» en lugar de la fila del teléfono cuando no hay teléfono conectado; con sesión propia, nombre y #placa (tocar → Sign out).
- Tests: LoginW1SinTelefonoTest (7). 204 en total, 0 fallos; assembleDebug OK. SIN INSTALAR; backend sin desplegar.

## 2026-12-09 (3) — Diagnóstico: la barra del sistema sale girada 90° (sin arreglar)

El usuario ve que, tras instalar la app en una W1 formateada, la barra superior del sistema sale girada 90° a la derecha. Pidió investigar sin arreglar. No había W1 por adb: el diagnóstico sale del código y del historial.

- **Causa:** Main, Recording y LoginActivity fijan `android:screenOrientation="landscape"`. Mientras una de ellas está delante, Android gira la pantalla entera respecto a su orientación natural, que es la que usa el sistema de fábrica.
  - La app lo compensa solo en lo suyo, con `Rotated(OVERLAY_ROTATION_DEGREES = -90)`, que además intercambia ancho y alto. El preview lo compensa en `applyPreviewTransform`, con +90.
  - SystemUI (barra, ajustes rápidos, menú de apagado, diálogos) no tiene compensación y sale girado.
  - Como la app es el lanzador y la pantalla de grabación armada está delante toda la guardia, el sistema queda girado casi siempre.
- La nota del 21-sep («la app no puede rotar SystemUI») era incompleta: el giro lo provoca nuestro landscape. El menú de apagado girado es el mismo problema.
- No escribimos ajustes persistentes de rotación: no hay `Settings.System` ni `user_rotation`.
- Arreglo propuesto, sin aprobar:
  - las tres activities en la orientación natural (portrait o nosensor);
  - quitar `Rotated(-90)`;
  - revisar el +90 del preview.
  - El vídeo, el directo y el visor usan la orientación del sensor; hay que verlos en la W1 igualmente.
- Para confirmarlo en la W1, con adb:
  - `dumpsys window | grep -E "mRotation|mLastOrientation"` con la app delante y con Ajustes delante;
  - `settings get system user_rotation`.

## 2026-12-09 (4) — Ramas: solo main, sin IA y develop

Pedido por el usuario. Queda una sola línea, sin forzar nada:

| Rama | Commit | Qué es |
|---|---|---|
| `main` | 96232fe | La antigua dev_cifrado, con la lógica de transcripción. Avanzó desde d4a4709 (9-ago). |
| `dev_production_noAIyet` | b2c9152 | Encima de main, sin IA. |
| `develop` | b0161a6 | Encima de la sin IA, con todo el desarrollo desde el 7-dic. Aquí sigue el trabajo, empezando por el giro de los controles del sistema. |

- Borradas en local y en remoto: dev_cifrado, dev_login_w1, dev_visor_postroll, dev_login_sin_telefono, dev_whisper_text, dev_device_owner, dev_install_assistant. Todas estaban contenidas en develop.
- La excepción es dev_install_assistant: sus 2 commits quedan en la etiqueta `aparcado-asistente-instalacion`.

## 2026-12-09 (5) — Arreglo: la app ya no gira los controles del sistema (develop, sin instalar)

Pedido por el usuario sobre el diagnóstico (3).

- Manifest: Main, Recording y LoginActivity pasan de `landscape` a `nosensor`, que es la orientación que ya usa el sistema. La barra, los ajustes rápidos y el menú de apagado deberían verse como en la W1 recién formateada.
- `OVERLAY_ROTATION_DEGREES` pasa de −90 a 0. `Rotated` solo intercambia ancho y alto con un cuarto de vuelta. Paneles, overlay de grabación, «Send to the server?» y teclado de login ya no se giran.
- Vista previa: `giroPreview(sensor) = sensor + PREVIEW_GIRO_EXTRA (180)`. Antes era sensor + 90 sobre una ventana ya girada +90; el resultado en el panel es el mismo. Con un cuarto de vuelta se reescala para cubrir la vista.
- Sin cambios: vídeo grabado, directo y visor, que se orientan con el sensor y no con la pantalla.
- Tests: GiroPantallaTest (3). 207 en total, 0 fallos; assembleDebug OK.
- **SIN PROBAR EN LA W1.** Qué mirar al instalar:
  1. Bajar la barra del sistema con la app delante: debe verse derecha.
  2. Los paneles (reposo, grabando, pregunta de envío, login) deben leerse derechos.
  3. La vista previa en pantalla: si sale cabeza abajo, `PREVIEW_GIRO_EXTRA` pasa a 0.
  4. Si la pantalla entera sale girada, la orientación natural no es la que suponemos.
  5. Un vídeo grabado y el visor deben salir como antes.

## 2026-12-09 (6) — «SIGN IN» no hacía nada (develop, sin instalar)

- Probado por el usuario: el giro se ve bien, pero pulsar «SIGN IN» no hace nada.
- Causa (adb): en reposo, delante está RecordingActivity armada, no MainActivity. Su `dispatchTouchEvent` consumía todos los toques salvo con la pregunta de envío abierta, así que el panel nunca recibía el toque. El SOS de ese panel tampoco respondió nunca al dedo.
- Arreglo: `tocaElPanel(armado, grabando, despierta, hayAviso)`. Si está armada, sin grabar, con la pantalla despierta y sin aviso, el toque pasa al panel.
- El SOS de ese panel sigue sin ser táctil (`onSos = {}`), como antes: un roce con el uniforme no debe lanzar un SOS. Hacerlo táctil lo decide el usuario.
- Tapar RecordingActivity con el login no suelta la cámara: no tiene onPause/onStop y `onSurfaceTextureDestroyed` devuelve false. Comprobar en la W1 que el pre-roll sigue tras entrar.
- 208 tests, 0 fallos; assembleDebug OK.

## 2026-12-12 — La app como propietaria del dispositivo (device owner): código listo, sin probar

Encargo de aeria-nexus-fd por decisión del usuario. Se hace en `develop`, no en una rama propia: el 9-dic el usuario dejó solo tres ramas.

Ya existía de septiembre, sin probar nunca en hardware: DeviceOwner.kt, FalconDeviceAdmin, device_admin.xml y tools/kiosco.sh. Nuevo:

- Permisos de ejecución concedidos solos: política AUTO_GRANT y los 6 permisos peligrosos del manifest (un test comprueba que no falte ninguno).
- `setUninstallBlocked`: no se puede desinstalar. `adb install -r` sigue funcionando.
- Hora automática obligatoria: `setAutoTimeRequired` y DISALLOW_CONFIG_DATE_TIME. `ajustarHora` la suelta un momento.
- DISALLOW_INSTALL_UNKNOWN_SOURCES. DISALLOW_SAFE_BOOT y DISALLOW_FACTORY_RESET ya estaban.
- **adb cerrado SOLO en release**: DISALLOW_DEBUGGING_FEATURES y ADB_ENABLED=0. En debug se fuerza abierto. Sustituye la regla de septiembre «nunca».
- La transferencia USB no se bloquea; un test lo vigila.
- Órdenes de mantenimiento por intent (renunciar, kiosco off, soltar, hora): solo en debug. En release, MainActivity está exportada y cualquier app podría mandarlas.
- `renunciar()` deshace también lo nuevo: desinstalación, hora, permisos, restricciones y adb.
- Actualizaciones de Nexus (TOR 128): siendo propietaria, la sesión de PackageInstaller instala sin preguntar. Health: `offered` con detalle `silent`.
- BootReceiver atiende MY_PACKAGE_REPLACED: tras actualizarse vuelven el servicio y la pantalla.
- tools/aprovisionar.sh: todas las W1 del hub en paralelo; CSV y un log por unidad.
  - Pasos: instalar → accesibilidad → permisos → device owner → (ALTA=1: alta IAM) → abrir la app. Con un APK release, abrir la app cierra adb.
- **Medido en la W1 (solo lectura):** tiene 1 cuenta, la local de contactos de Unisoc (`sprd.com.android.account.phone`), que bloquea `set-device-owner`.
  - El script esconde Contactos un momento (`pm uninstall -k --user 0`), pone el rol y la devuelve (`install-existing`).
  - Android Studio instala la app como TEST_ONLY: `dpm remove-active-admin` también sirve de salida.
- Tests: DeviceOwnerPoliticasTest (5). 213 en total, 0 fallos; assembleDebug OK.
- **Pendiente:** el usuario instala el APK y después se aprovisiona la W1 (OK dado). Decisión abierta del quiosco (barra del sistema) y de qué pasa con un reformateo.

## 2026-12-12 (2) — Carrusel de botones en pantalla, Bluetooth y wifi desde la app, F3/F4 (develop, sin instalar)

Pedido del usuario: botones en pantalla para lo que hacen los físicos, con deslizamiento horizontal (icono + etiqueta); Bluetooth y wifi gestionados desde la app (la barra del sistema la bloquea el quiosco); formatear desde la app.

- `CarruselBotones.kt` (HorizontalPager). Páginas: REC/STOP, SOS, PTT, LIGHT, IR, BT, WIFI, SIGN IN.
  - Barra superior con la batería y el teléfono (grabando: ● y el tiempo); puntos de página abajo.
  - Se ve en reposo y grabando; al empezar o parar de grabar vuelve a la primera página.
- Grabar y SOS siguen el MISMO camino que los botones físicos: `BtServerService.atenderBoton`, sacado del receptor del firmware, y `botonEnPantalla(keyCode)`.
  - SOS: mantener 2 s con un anillo de progreso.
  - PTT: mantener para hablar (`pttEnPantalla`).
- Toques en la pantalla de grabación (`destinoDelToque`): pregunta → sus botones; aviso → cerrarlo; pantalla en reposo → el primer toque solo despierta; si no, al carrusel.
  - Grabando, la pantalla vuelve a reposo tras 20 s sin tocar. Sustituye al «un toque alterna reposo ↔ vista previa».
- `RadiosUnidad.kt`: Bluetooth y wifi on/off y paso a la siguiente red wifi guardada (franja inferior de la página WIFI).
  - Las redes nuevas, con contraseña, llegarán por el teléfono o Nexus: está sin hacer.
- IR: `ModoNoche.irForzado` (auto → on → off); null deja decidir al sensor como siempre.
- LIGHT: la linterna es Camera1 y no funciona con la cámara armada, igual que con el botón. La página lo dice en pantalla.
- **F3/F4:** `ButtonAccessibilityService` ponía también el IR (F3) y la linterna (F4).
  - Hoy el servicio está apagado en la W1, pero los guiones de aprovisionamiento lo encienden: un SOS habría encendido el IR y grabar, la linterna.
  - Ya no consume ninguna tecla.
- Pendiente (fase B): «Reiniciar la unidad» (borrar lo nuestro sin tocar identidad ni rol) y el borrado de fábrica por orden firmada de Nexus, con contrato a acordar. No hay función para borrar incidentes y la W1 no verifica aún firmas de Nexus.
- Tests: CarruselBotonesTest (5) y toques en GiroPantallaTest. 218 en total, 0 fallos; assembleDebug OK. SIN INSTALAR ni probar.

**Horas 12-dic (2):** 3 h de desarrollo, decididas por el usuario (carrusel, Bluetooth y wifi, F3/F4). Fila BC-44 enviada a Nexus. Commit 289edc1.

## 2026-12-13 — El APK release salía sin firmar

Causa: el `local.properties` de este PC no tenía las cuatro propiedades `RELEASE_*`. Sin ellas, `build.gradle.kts` omite a propósito la signingConfig y sale `app-release-unsigned.apk`. Se copiaron del móvil, con el mismo keystore (`~/.android/falconone-release.jks`). `assembleRelease` da ahora `app-release.apk`, firmado con CN=FalconOne (SHA-256 ddc59fd4…), verificado con apksigner. Ningún fichero del repo cambia, porque local.properties no va a git.

## 2026-12-13 (2) — ¿Lista para entregar a producción? Todavía no

El código no mezcla las identidades: el oficial se congela por incidente y la subida lleva su officer_user_id y su binding_id. Pero no se ha probado nada en release.

Riesgos abiertos:
- `EXIGIDO` sigue en false.
- Si el oficial A no cierra la sesión de la W1, lo que grabe B sin entrar queda a nombre de A.
- Sin teléfono, el SOS no llega a Nexus.
- La W1 de pruebas lleva el debug: hace falta una segunda unidad.

Lista de la prueba en `docs/prueba-entrega-entre-turnos.md`. Enviadas 6 preguntas a aeria-nexus-fd.

Respuesta de Nexus:
- Bloquean la entrega: el keystore de release, la migración 0046 en producción y el device owner sin probar.
- El SOS sin teléfono ya existe en Nexus (`/api/sos/start`), pero la W1 no lo llama.
- Para la sesión, Nexus propone cerrarla en carga o dock y por inactividad, y mostrar siempre al oficial.
- Nexus ha enlazado nuestra lista en la §9 de prueba-de-turno.md.

## 2026-12-13 (3) — Botones de pantalla demasiado sensibles (develop, sin instalar)

El PTT abría el micro al primer contacto, así que cada swipe que pasaba por su página emitía. Ahora PTT y SOS esperan 300 ms con el dedo quieto (`PULSACION_ARMADO_MS`); si el dedo se desplaza antes, el pager se queda el gesto y no pasa nada.

El resto de botones usa `Modifier.tocar` en vez de `clickable`: el toque solo vale si el carrusel está quieto al tocar y al soltar (`carruselQuieto`). Así no se activa un botón al parar la página a medio pasar. Se usa rememberUpdatedState para que el refresco de cada segundo no corte un toque en curso. 220 tests, 0 fallos.

## 2026-12-13 (4) — SOS sin teléfono y cierre de sesión al cargar (develop, sin instalar)

Decisiones del usuario:
- el SOS directo a Nexus;
- cerrar la sesión de la W1 al cargar o en el dock;
- falconone-release.jks como keystore definitivo.

**SOS sin teléfono.** `SosNotifier.inicio` ya usaba el token de la sesión de la W1 sin teléfono, pero solo avisaba al entrar en Agora. Ahora avisa en cuanto se pide el SOS y lleva la posición propia (latitude, longitude, position_source=bodycam y accuracy_m, con menos de 10 min). Sin teléfono, el vídeo depende del token de Agora; está preguntado a Nexus.

**Cierre al cargar.** `cargaReceiver` (POWER_CONNECTED y DOCK_EVENT) llama a `SesionW1.alEnchufar`: logout y aviso «Signed out: bodycam on charge». En debug con adb activo no se cierra, para poder trabajar con el PC.

223 tests, 0 fallos. La migración 0046 está confirmada en producción. Los oficiales A y B los crea Nexus cuando el usuario se lo confirme en su sesión.

## 2026-12-13 (5) — Agora sin teléfono y el agente siempre en pantalla (develop, sin instalar)

**Agora sin teléfono.** `AgoraDesdeNexus` llama a POST /api/agora/token con la sesión de placa y PIN, sin bwc_id (sos-and-proxy §2.8). Las horas se pasan a segundos relativos con la cabecera Date del servidor y se aplican como las líneas AGTOKEN y AGKEY del teléfono. Se pide al entrar y al lanzar un SOS. Con token null se entra sin token.

**Agente en pantalla** (decisión del usuario dicha a Nexus): una línea fija bajo la barra del carrusel con nombre, placa y hora, o «No session initialized» en ámbar.

Los SOS duplicados los junta el backend por bwc_id. 225 tests, 0 fallos.

## 2026-12-13 (6) — Batería más grande en el carrusel (develop, sin instalar)

«BAT nn%» pasa de 15 a 18 (+20 %) y se aparta del borde izquierdo 0,6 veces su tamaño de letra (~11 dp). La barra superior pasa de 20 a 24 dp de alto. 225 tests, 0 fallos.

Ajuste: «BAT nn%» a 22, barra superior de 26 dp y margen izquierdo de 19,8 dp (10,8 + 9).

Ajuste: la línea del agente («No session initialized» o nombre · placa · hora) pasa de 13 a 25, en hasta 2 líneas (decisión del usuario).

Ajuste: las frases de los botones («Tap to record», etc.) pasan de 15 a 22.

## 2026-12-15 — ¿Es final el release firmado? Todavía no: el aprovisionamiento no servía con release

El `app-release.apk` del 13-dic (23:12) lleva todo `3aec0bd`. Está firmado con FalconOne (ddc59fd4…), no es depurable y es versionCode 5 / 1.4.

Fallos encontrados al revisarlo:
1. **Faltaba la dirección de Nexus.** Ni el APK ni ningún script ponían `upload.conf`. Una unidad en release no subía, no entraba con placa y PIN, no avisaba del SOS y no recibía actualizaciones, y sin adb ya no había forma de arreglarlo. Arreglado: `aprovisionar.sh` escribe `upload.conf` (BASE_URL y API_URL de producción, sin token) y comprueba que ha quedado antes de abrir la app. URLs pendientes de confirmar con Nexus.
2. **El alta no funciona con release.** `alta-bodycam-iam.sh` necesita run-as (solo en debug). El script se niega a ALTA=1 con release: el alta va por el teléfono. Con release, el BWC del CSV sale como «(sin alta o release)».

Pendiente para llamarlo final: subir la versión (por ejemplo 1.5 / code 6), probar la entrega entre turnos en una W1 nueva y hacer la copia de seguridad del keystore.

Nexus confirma las URLs de producción. Choque: la Raspberry de descarga usa adb y el release lo cierra. Opciones enviadas a Nexus (MTP + descarga_pc.json recomendada, adb en release o descarga por red). Decide el usuario.

## 2026-12-15 (2) — aprovisionar.sh para la Raspberry (decisión del usuario)

La Pi prepara las W1 nuevas por adb y luego copia por MTP. El script ahora:
- acepta `RUTA.apk [SERIE ...]`;
- comprueba la firma del APK con apksigner antes de tocar nada (falconone-release; FIRMA=no para debug);
- comprueba que la unidad responde por adb y, si se da MODELOS, su modelo;
- devuelve códigos de salida por motivo (0 preparada; 2 uso; 3 sin adb; 4 firma; 5 modelo; 10-16 por paso);
- escribe el CSV en REGISTRO.
Probado en este PC sin unidad: firma buena y mala, sin APK, sin apksigner y serie inexistente.

Nexus: la Pi ya ejecuta aprovisionar.sh (MODELOS=DSJ-ZXAN9A1) y la copia por MTP está probada con BWC-7D6F (27 .fev, 717 MB en 40 s, sha verificados). Falta el aprovisionamiento completo con una W1 nueva y el release.

## 2026-12-16 — APK release para la primera prueba de aprovisionar.sh

Nexus avisa de que el usuario ha restablecido de fábrica la W1 de pruebas (antes BWC-7D6F). Se pierden sus claves y la ficha queda huérfana en Nexus. También se perdió INC_000061, y el usuario lo sabía. La W1 está conectada a la Raspberry para la primera prueba completa de aprovisionar.sh, y Nexus pide un release reciente.
- `assembleRelease`: Gradle lo da por actualizado. El APK de las 23:12 del 13-dic es posterior al último cambio de código (23:04) y al commit 3aec0bd, y lleva todo lo de develop.
- Firma: ddc59fd4… (falconone-release). SHA-256 del APK: 4c2982eb…c4ed4c3. Versión 1.4 / 5.
- Contenido comprobado en el dex: «No session initialized», cierre al cargar, agora/token y retardo del PTT.
- Ruta enviada a Nexus. Queda pendiente saber si el teléfono de pruebas lleva el release para el alta: pasar de debug a release obliga a desinstalar.
- Propuesto al usuario (sin decidir): un botón de formateo en la W1 solo con sesión de superadmin, con el permiso dado por Nexus, solo con conexión, registrado en Nexus y bloqueado si hay evidencia sin subir.

**Resultado (Nexus, 16-dic 02:17, hora de Manila):** primer aprovisionamiento real correcto desde la Pi, en la W1 30393016471440 de fábrica con el release 1.4/5:
- se instala; queda como device owner; Contactos se reinstala; la app arranca;
- adb lo cierra la app (pasa de 1782:4002 a 4001); código de salida 0.
- MTP con release y quiosco: funciona; la Pi ve FalconOne/ sin tocar la notificación USB.

Comprobado en el código: un teléfono debug puede hacer el alta de una W1 release. La W1 no mira la firma del teléfono, y el teléfono solo exige HTTPS en release.

Falta:
- el alta por el teléfono;
- una grabación para probar la copia MTP de punta a punta.

## 2026-12-16 (2) — La Pi no copia nada: el índice no se regeneró, y el reloj de la W1 marca 2024

Nexus informa: descarga_pc.json tiene 89 bytes y `ficheros: []`, con generado_ms del 2024-01-01 a las 00:51. Hay un INC_000001 grabado a las 05:41 (NOAGENT, con .fev, manifest.json.fev y el .mp4 en claro).

**Causa:** DescargaPc publica el índice solo en el paso de desconectado a conectado de USB_STATE (y con el sticky al arrancar el servicio). La W1 sigue en el cable de la Pi desde el arranque, así que no ha habido otro flanco. Para la prueba: desenchufar y volver a enchufar.

**Reloj:** tras el reset de fábrica no hay wifi ni NITZ. La orden de hora por intent está bloqueada en release, así que el reloj sigue en 2024 y la evidencia sale con fechas falsas.

**Riesgo:** con MTP abierto, el .mp4 en claro (EVD-007) se puede copiar desde cualquier PC hasta que llegue el recibo.

Propuestas al usuario, sin programar:
- publicar el índice también al cerrar cada incidente y al borrar el claro;
- dar la hora a la W1 desde el GNSS, desde el teléfono al emparejar o desde un fichero de la Pi, y marcar como «hora no fiable» lo grabado con el reloj antes de la fecha de compilación;
- decidir qué hacer con el claro visible por MTP.

## 2026-12-16 (3) — Índice al cerrar y hora por GPS (decisión del usuario; develop, sin instalar)

Decisiones del usuario: 1) que el índice se actualice; 2) la hora, del GPS de la cámara; 3) pregunta por el coste de cifrar (respondida, sin decidir nada).
- **Índice:** `DescargaPc.alCambiarEvidencia()` lo rehace al cerrarse un incidente (`CierreIncidente.completar`) y al cifrarse una foto (`PhotoEvidence.ensureSealed`), además de al enchufar. `FalconApp.contextoSiHay()` es nuevo.
- **Hora (`HoraGnss.kt`, nuevo):**
  - al arrancar el servicio y con `ACTION_POWER_DISCONNECTED`, enciende el GNSS (uso `hora`) hasta 15 min;
  - con un fijo EN VIVO (la última conocida no vale), de menos de 30 s, con hora ≥ 2026-12-01 y una desviación de más de 2 min, llama a `DeviceOwner.ajustarHora(..., volverAAutomatica = true)`, que vuelve a encender AUTO_TIME y setAutoTimeRequired;
  - nunca durante RECORDING: espera al siguiente fijo;
  - también mira los fijos de los otros usos (teléfono, grabación).
- `PosicionGnss`: `anotar(l, enVivo)` separa los fijos en vivo de la última conocida.
- Tests: `HoraGnssTest` (6), que encontró un fallo de redondeo (un fijo 1 ns en el futuro pasaba). 231 tests, 0 fallos.
- Release nuevo: firma ddc59fd4…, SHA-256 c51b0080…, todavía 1.4/5. Propuesto 1.5/6 antes de distribuirlo.
- Sin probar en la W1. No está verificado que el `Location.time` de la W1 venga del GNSS.
- Caso límite conocido: si el reloj iba ADELANTADO y se corrige hacia atrás, el anillo de pre-roll (ordenado por nombre) puede quedar desordenado hasta que el reloj alcance los nombres viejos. El tope por número evita que crezca.

## 2026-12-16 (4) — Nada en claro en /sdcard y versión 1.5 (6) (decisión del usuario; develop, sin instalar)

El usuario eligió la opción a: el claro, a privado. También pidió subir la versión.
- `EvidenceStore`:
  - `claroRoot = filesDir/claro`;
  - `bufferDir` pasa a `claro/buffer`;
  - nuevos: `claroDir(id)` (crea también la carpeta pública), `claroSinCrear`, `claroDe` y `cifradoDe(id, plain)`, que pone el .fev en la carpeta pública;
  - `incidentSegments` lee el privado y, si queda algo viejo, el público.
- `adoptIntoIncident`, `IncidentAssembler` (tmp y final) y el proxy en claro, a privado. El cifrado de `CierreIncidente`, `UploadService` y `IncidentProxy` escribe el .fev en la carpeta pública.
- `EstadoIncidente.leer(publica, privada, claro)`: vídeos, temporal y piezas de las dos carpetas.
- `PhotoEvidence`: el JPG va a `claro/photos`; el .fev, a `FalconOne/photos`; `plainOf` mira las dos.
- `MudanzaClaro.kt` (nuevo), en un hilo al arrancar BtServerService:
  - vacía el anillo viejo (mueve los retenidos);
  - muda .mp4, `assembling.tmp` y `segmentos/` de cada incidente, con la reserva de cierre y solo si hay algo que mover;
  - muda las fotos y borra los proxys en claro;
  - copia a `.mudanza`, comprueba el tamaño, renombra y después borra el original.
- `FileServerService` (solo debug) busca también en privado.
- Sigue expuesto: el VID_/IMG_ de la raíz, del modelo anterior; en las unidades nuevas no existe.
- Supuesto sin verificar: en la W1, /sdcard es emulado sobre /data, así que no ocupa más y el rename anillo → incidente sigue sin copiar bytes.
- versionCode 6, versionName 1.5. Release con SHA-256 8a9c5042…, firma ddc59fd4….
- Tests: `ClaroPrivadoTest` (6, nuevos); `CierreTest` bloquea ahora la carpeta privada. 237 tests, 0 fallos.
- Sin probar en la W1. Avisado a Nexus: por MTP ya no se ven buffer/ ni los .mp4, y queda una fila nueva para la release-checklist.

## 2026-12-16 (5) — Wifi sin redes nuevas y W1 release imposible de dar de alta (diagnóstico)

El usuario: el botón de wifi solo enciende y apaga, y el teléfono no puede hacer nada por BT.
- **Wifi:** `RadiosUnidad` solo enciende o apaga y salta entre las redes YA guardadas. Tras el reset no hay ninguna. Añadir una red nueva no existe.
- **BT:** la W1 no tiene identidad, porque el reset borró las claves, y el emparejamiento responde «AUTH_FAIL: esta bodycam no está dada de alta».
- **Fallo grave descubierto:** una W1 release NO tiene forma de darse de alta. El alta solo existe por intent de adb en debug (`atenderAltaDeIdentidadDebug`). Ni la W1 ni el teléfono tienen PROV_CSR/PROV_CERT por BT. Corrige lo dicho el 16-dic (1)-(2), que el alta «iba por el teléfono». Corregido ante Nexus.
- Propuesto al usuario, sin decidir:
  - alta hecha por la Pi al aprovisionar: órdenes de alta en release solo si la unidad no tiene identidad, y token de enrolamiento en la Pi;
  - wifi por QR leído con la cámara de la W1 (el formato de compartir wifi de Android) y/o un `wifi.conf` que deja la Pi.

## 2026-12-16 (6) — Alta por la Raspberry y wifi por QR o wifi.conf, v1.6 (7) (decisión del usuario; develop, sin instalar)

El usuario decidió 1a (el alta la hace la Pi) y 2c (QR y fichero).

**Alta (`AltaPorCable.kt`, nuevo, sustituye a `atenderAltaDeIdentidadDebug`):**
- las mismas órdenes de intent (`bwc_enroll`, `bwc_cert`, `bwc_anchor`, `bwc_user_anchor`), ahora también en release, pero SOLO sin certificado emitido y con adb encendido;
- el CSR va a `/sdcard/FalconOne/alta/bwc.csr.pem` y el resultado a `alta/resultado.txt`;
- `alta/estado` se escribe en cada arranque;
- tras «OK», `aplicarPoliticas` a los 8 s, que cierra adb;
- `BodycamIdentity.dadaDeAlta()` es nuevo;
- `DeviceOwner.adbAbierto(debug, dadaDeAlta)`: la release sin alta deja adb abierto.

**Wifi:**
- `RedWifi.kt` (formato `WIFI:` con escapes; WPA/WEP/abierta/oculta; sustituye la red del mismo nombre; las claves no van al log);
- `EscanerQrWifi.kt` (ZXing core 3.5.3, sobre los JPEG del visor: no corta el pre-roll; 60 s; cancelable);
- en el carrusel, la franja WIFI pasa por las redes guardadas y, tras la última (o sin ninguna), lee un QR («Add by QR ›» / «Show Wi-Fi QR ✕»);
- `wifi.conf` se importa al arrancar y al desenchufar, y se BORRA.

**`aprovisionar.sh`:**
- ALTA=1 por defecto: paso 6c contra `{API_URL}iam/devices/enroll` con el token (IAM_ENROLLMENT_TOKEN o /etc/aeria/alta.token); guarda la respuesta antes de instalar;
- WIFI_CONF opcional;
- códigos 17 (token) y 18 (409 → «Allow re-enrollment»);
- quitado un CR literal en `tr -d`.

Tests: `AltaYWifiTest` (10). 246 tests, 0 fallos. Release 1.6 (7) con SHA-256 319b1a32…, firma ddc59fd4….

**Sin probar:** en la W1 y contra Nexus (falta el token). Encargo a Nexus, guardado también en su memoria: token, regla de disparo SIN_ALTA y cómo pasar la W1 de pruebas a la 1.6.

**Riesgo aceptado:** una release sin alta tiene adb abierto. Sin identidad no puede emparejarse ni subir.

Respuesta de Nexus: en producción el secreto de enrolamiento está vacío, así que `devices/enroll` acepta a cualquiera. Nexus propone al usuario una clave de integración `nxk_` con el permiso `device.enroll` para la Pi (revocable y auditada). El script sirve tal cual; sin token no intenta el alta. Pendiente del usuario.

## 2026-12-16 (7) — Actualización de la app desde el dock por MTP (encargo de Nexus aprobado por el usuario; develop, sin instalar)

- `descarga_pc.json` lleva `app: {version_name, version_code}`.
- `ActualizacionApp`:
  - `vigilarDock` cada 15 s mientras USB_STATE está conectado (lo arranca y lo para `DescargaPc.receptor`);
  - `revisarDock`: `/sdcard/FalconOne/actualizar/app.apk` (solo si el tamaño es estable) → copia a cacheDir con sha256 → BORRA el de /sdcard → `comprobar` (paquete, más nuevo, mismo firmante) → `ofrecerCuandoSePueda` (silenciosa como DO; espera nueva «closing» con `CierreIncidente.cerrando()`);
  - `actualizar/resultado.txt`: OK (lo escribe `alArrancar` en la versión nueva, por la marca privada `actualizacion_dock`), RECHAZADO o PENDIENTE, con MediaScanner.
- Tests: `ActualizacionDockTest` (5). 251 tests, 0 fallos. Release 1.6 (7) con SHA-256 a4739d1d….
- Formato confirmado a Nexus. Solo existe desde la 1.6: la W1 de pruebas (1.4) sigue necesitando reset y aprovisionar.

## 2026-12-16 (8) — La W1 de pruebas (1.4 release) no deja entrar ni formatear: diagnóstico

- **Login con placa y PIN imposible por dos motivos:** sin wifi guardada, no llega a Nexus («No connection»); y sin alta, el reto no se puede firmar con un certificado emitido, así que Nexus la rechazaría igualmente («This bodycam is not active»).
- **No hay botón de formateo:** el de superadmin no está programado (propuesta sin decidir). Ajustes está fuera del quiosco, y la política DISALLOW_FACTORY_RESET bloquea el restablecimiento de Android.
- **Única salida:** el borrado desde **recovery** (botones físicos con la unidad apagada), que está por debajo de Android y no lo bloquean las políticas. No conocemos la combinación de la W1: preguntar a YIMAO. Sin cuenta de Google no hay bloqueo FRP después.
- Con la 1.6 este callejón no se da: sin alta deja adb abierto, el wifi se añade por QR y se actualiza por el dock.

- 16-dic: el usuario pidió formatearla «como sea» (OK explícito para borrar INC_000001). El recovery no le funciona. En este PC la W1 sale solo como MTP (VID_1782&PID_4001, serie 30393016471440), sin adb. La 1.4 no tiene ninguna orden por BT ni por fichero para wifi, alta o borrado. **Desde aquí no se puede formatear.** Quedan dos vías del fabricante: la combinación de recovery o el modo descarga de Unisoc (ResearchDownload/UpgradeDownload con el .pac oficial). Ambas hay que pedirlas a YIMAO. No se descarga firmware de terceros.

- 16-dic: firmware encontrado: `C:/Users/lilia/Desktop/AeriaOne/YIMAO_C16_TFT_PIX64-user-native_SHARKLE_9_LL_SIN.pac` (3,9 GB, BP_R1.0.0, producto YIMAO_C16_TFT_PIX64; 35 imágenes, entre ellas system, vendor, userdata, prodnv, phasecheck y recovery). Cuadra con la W1 (SC9832e = SHARKLE, Android 9, user, YIMAO). En este PC NO están ResearchDownload/UpgradeDownload ni los drivers SPRD/Unisoc; solo `Downloads/UNISOC NPI Download User Guide V3.0.pdf`. Faltan la herramienta y el driver (pedirlos a YIMAO; si no van firmados, Smart App Control puede bloquearlos y NO se desactiva) y el botón del modo descarga. Al cargar: no borrar ProdNV/PhaseCheck (calibración e IMEI).

## 2026-12-16 (9) — Reinicio y borrado de fábrica desde Nexus: encargado

- El usuario aprueba que Nexus pueda ordenar a la W1 un reinicio y un borrado de fábrica.
- La orden va firmada y llega por el móvil (`DEVICE_CMD`) o por un GET directo. La W1 manda un acuse por cada orden.
- El borrado se rechaza si hay evidencia sin subir, salvo que se fuerce con doble confirmación.
- Solo funciona en una W1 dada de alta y con la app como propietaria. Tras el borrado vuelve al servicio por el dock.
- Encargado a aeria-nexus-fd, que redacta el contrato. La W1 lo programa cuando exista.
- Caso aparte: la W1 de un compañero, con la 1.4 debug, sin alta y sin red. Solo se puede arreglar por cable con `aprovisionar.sh` y la 1.6 debug (misma clave debug, o compilarla en el PC donde se compiló la 1.4). La 1.4 no se actualiza por el teléfono.

## 2026-12-16 (10) — aprovisionar.sh se puede relanzar sobre una W1 ya aprovisionada

- Nexus ya acepta el alta con una clave nxk_ con el permiso device.enroll. Lo tiene en local, sin desplegar.
- La Pi relanzará `aprovisionar.sh` si la W1 está en SIN_ALTA.
- Cambio en la instalación:
  - si el base.apk de la unidad tiene el mismo sha256 que el APK, no se reinstala (reinstalar mataría la app);
  - si la unidad lleva una versión más nueva (INSTALL_FAILED_VERSION_DOWNGRADE), se deja y sigue. Antes daba FALLO 12.
- md5 nuevo: bd933477966ede137f71ea28fc3f8a8e.
- Riesgo pendiente: el alta hace `am force-stop`, y si la W1 está grabando en el dock mata la grabación. Propuesta para la siguiente versión: publicar el estado de grabación en alta/estado para que la Pi espere.
- Hecho en develop para la siguiente versión: `alta/estado` = `SIN_ALTA OCUPADA <recording|sos|live|ptt|closing>` mientras no se puede cortar la app (`AltaPorCable.textoEstado`). Se reescribe al arrancar y cada 15 s con el USB puesto, solo si cambia. La Pi relanzará el alta únicamente con `SIN_ALTA` a secas. Aviso a Nexus: `dumpsys media.camera` no sirve porque el pre-roll mantiene la cámara siempre abierta. 252 tests, 0 fallos.

## 2026-12-16 (11) — Barra del sistema y Ajustes dentro del kiosco (etapa de pruebas)

- Pedido del usuario: volver a tener la barra superior para entrar en Ajustes «al menos en esta etapa».
- Nuevo `BuildConfig.BARRA_SISTEMA`, `true` por defecto. Para producción se pone `BARRA_SISTEMA=false` en local.properties.
- Con la barra activada, `aplicarPoliticas`:
  - no desactiva la barra de estado;
  - el anclaje admite notificaciones, información del sistema e inicio, además del menú de apagado;
  - `com.android.settings` puede abrirse anclado, e inicio devuelve a la app porque es el lanzador.
- Se aplica en cada arranque de la app, así que volver a cerrarlo no exige el cable.
- Siguen en pie las restricciones: borrado de fábrica, hora, fuentes desconocidas, usuarios y modo seguro.
- 253 tests, 0 fallos. Sin probar en la W1 ni instalar.

## 2026-12-19 — Idioma del aparato: diagnóstico (sin cambios)

- Lo pide el usuario a través del móvil: las dos apps en el idioma del aparato.
- En la W1 no se fuerza ningún idioma. Los textos (unos 80-100 visibles) están en inglés en el código, y algunas notificaciones están en español. La única hora en pantalla es HH:mm.
- Propuesta: el rótulo quemado del vídeo, que es evidencia, en un idioma fijo.
- El idioma del sistema solo se puede cambiar desde Ajustes con BARRA_SISTEMA (develop).
- Falta la lista de idiomas.

## 2026-12-19 (2) — La W1 en el idioma del aparato (plan común con el móvil)

- Confirmado por el usuario a través del móvil. Los textos de pantalla pasan a `res/values/strings.xml` (inglés, por defecto, unos 95) y `values-es/strings.xml`. No se fuerza ningún idioma.
- `Textos.kt`: `tx(R.string.x, args)` con el contexto de la app.
- Cubre carrusel, login (§4.6), «Send to the server?», avisos, línea de subida, enlace y notificaciones (las que estaban en español quedan en inglés por defecto y en español en values-es).
- El color de la línea de subida se decide ahora por `ProgresoSubida.situacionVisible()`, no comparando el texto.
- Fuera del cambio: VideoStamper (evidencia), Rsp.error, nombres de fichero, ISO y HH:mm. Las etiquetas cortas (REC, STOP, ON/OFF, SOS, PTT, BT, WIFI…) se quedan iguales en español.
- Tests: `isIncludeAndroidResources`; AltaYWifiTest y CarruselBotonesTest pasan a Robolectric; IdiomaTest nuevo (en, es y fr → en). 256 tests, 0 fallos; lintVitalRelease OK.
- Ojo: MissingTranslation es error en release, así que cada values-xx nuevo debe traer todas las cadenas.
- Las cadenas con dobles espacios van entre comillas en el XML.
