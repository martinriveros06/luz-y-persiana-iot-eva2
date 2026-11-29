# Luz y persiana · Revisión independiente de la preentrega simulada

**Revisión:** Claude, 16–17 de noviembre de 2026, en el equipo de Julio (Remote Control).
**Base revisada:** APK 0.2.0, SHA-256 `5c1ef39a4a47786f74354b95b8a246f81c80441e43c5f02e4465cb4732de3d6a` (coincide en `outputs`, ES2 y en lo instalado en ambos AVD).
**Candidato generado:** APK 0.2.1, SHA-256 `1dc6c46fddf44dd2980f2fc56d7b003109445aaafbd55631755182c991748966`.
**Entorno de esta revisión:** AVD `LuzNodo` (emulator-5554, wlan0 10.0.2.16) y `LuzPanel` (emulator-5556, wlan0 10.0.2.17), Android 16/API 36, Emulator 37.2.13, Wi-Fi virtual (netsim), JDK 17.0.21, Gradle 8.13, ADB 37.0.1.
**Carpeta de esta revisión:** `work/android-validation/revision-claude-20261116/` (todo lo nuevo está aquí; no se tocó el APK 0.2.0, sus evidencias, el README, CONTINUIDAD ni el mapa).

## 1. Veredicto y alcance real

**La preentrega simulada se sostiene.** Repetí P1, P3, P4, P5, P6, P7 y S1 sobre el mismo APK 0.2.0 y los siete dieron **PASS** con evidencia nueva. P2 vio las posiciones correctas, pero su medición de 2 s quedó **NO EJECUTADA** en esta revisión (ver §4).

Además diseñé nueve pruebas dirigidas (D1–D9) para lo que P1–P7 no cubre bien: reconexión sin reiniciar, rotación, estado del panel tras un fallo, segunda denegación del permiso. Encontré **cuatro defectos reproducibles en 0.2.0** y un quinto que destapó la primera regresión. Ninguno invalida un PASS histórico; dos de ellos sí pueden costar en una demostración en vivo (rotación y mensaje de estado equivocado). Los corregí con cambios pequeños en el candidato **0.2.1**, que compila con Lint 0 errores y 14 advertencias (las mismas 14 de 0.2.0) y pasó la regresión completa (ver §4).

Qué **no** cubrí: no tengo la lista de cotejo ni la escala del AAI, así que no afirmo cumplimiento académico; no medí P2 con capturas temporizadas porque el Python del equipo no tiene Pillow (instalarlo requiere tu autorización); no probé en teléfonos físicos (fuera de alcance por decisión docente).

## 2. Hallazgos por prioridad

### Alta (afectan la demostración o el comportamiento seguro visible)

**H1 · Rotar el panel cierra la sesión sin aviso y deja al nodo en automático.**
- Dónde: `AndroidManifest.xml:12` (sin `configChanges`) junto con `MainActivity.kt` `onStop()` (~línea 150 en 0.2.1), que cierra la sesión cuando Android recrea la actividad.
- Guía: §3.7, «no se pierde al rotar el teléfono ni al cambiar de pantalla».
- Impacto: un giro accidental del emulador o del teléfono durante la demostración corta el enlace; el panel vuelve a «Conexión» como si nunca se hubiera conectado y el nodo informa «Enlace perdido».
- Comprobación: D7. En 0.2.0 → **FAIL** (`panel_volvio_a_conexion: true`, nodo «Enlace perdido. La persiana vuelve a automático.»). En 0.2.1 → **PASS** (el panel conserva manual y la orden «Cerrar» se confirma después de rotar).
- Corrección: `android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboard|keyboardHidden|navigation"`. La interfaz está construida en código y es una sola columna con scroll, así que no necesita recrearse al rotar. Es la forma mínima; la alternativa de la guía (estado en un objeto `Sesion` fuera de la actividad) es un cambio de arquitectura que conviene dejar para el Hito 5.

**H2 · El panel sigue mostrando «Confirmado: abrir persiana» cuando el nodo ya cerró por fallo de sensor (y después de recuperarlo).**
- Dónde: `MainActivity.kt` rama `Message.Confirmed` (línea 443 en 0.2.0): el texto de estado sólo cambiaba con otra confirmación o con el cierre de la sesión.
- Guía: §3.11 «el panel refleja la confirmación (ACK)»; proyecto S1 (posición segura visible).
- Impacto: en S1 el panel muestra a la vez «Persiana · cerrada (0°) / Modo · seguro» y, arriba, «Confirmado: abrir persiana». Se ve en la captura histórica `evidencias/S1-fallo-2-panel.png`. Ante el docente es contradictorio.
- Comprobación: D5. En 0.2.0 → **FAIL** (`durante_el_fallo` y `tras_recuperar`: «Confirmado: abrir persiana»).
- Corrección: el panel guarda la condición que hace verdadero el último mensaje (`statusHolds`, líneas 83, 435–441, 458, 468, 508). Cuando una lectura ya no la cumple, el estado pasa a «Sin lectura válida. Persiana en posición segura.» o «Conectado por Wi-Fi local». La primera versión de 0.2.1 dejaba «Sin lectura válida» después de recuperar el sensor (quinto hallazgo, H2b); se corrigió vigilando también ese texto.

### Media (usabilidad y robustez de P7)

**H3 · Tras la segunda denegación de notificaciones, el botón «Habilitar notificaciones» no hace nada.**
- Dónde: `MainActivity.kt` `requestNotifications()` y `onRequestPermissionsResult()` (líneas 568–607 en 0.2.0).
- Guía: §3.10 y §4.2 P7 «Mensaje claro en pantalla»; S5 sobre permisos en contexto.
- Impacto: desde Android 11, después de dos denegaciones el sistema marca el permiso `USER_FIXED` y deja de mostrar el diálogo. La app seguía llamando a `requestPermissions`, que vuelve sin mostrar nada. El P7 histórico pasa porque el guion borra esas marcas antes de probar; un usuario real queda sin salida.
- Comprobación: D6. En 0.2.0 → la segunda denegación queda `USER_FIXED` y el tercer toque no abre diálogo ni Ajustes (`abrio_dialogo_o_ajustes: false`; captura `D6-tercer-toque-panel.png`). Nota: mi primer guion marcó D6 como PASS por un criterio demasiado laxo (cambio de texto en pantalla); el dato decisivo es que no se abrió nada.
- Corrección: si el resultado es negado y `shouldShowRequestPermissionRationale` es falso, el botón pasa a «Abrir ajustes de notificaciones» con un texto que explica que la conexión y los mandos funcionan igual. En 0.2.1, D6 abre `com.android.settings`.

**H4 · El nodo no muestra su IPv4; hay que sacarla por ADB.**
- Dónde: `MainActivity.kt` `handleEvent(WaitingForPanel)` (línea 393 en 0.2.0) sólo muestra el puerto.
- Guía: §3.5 «el nodo abre un ServerSocket en el puerto 5050 y muestra su IP»; mockup §2.3 «Equipo o IP».
- Impacto: para la demostración hay que tener una terminal con `adb shell ip addr`, que además devuelve también `eth0` (10.0.2.15), lo que invita a errores.
- Comprobación: D8. En 0.2.0 → **FAIL** (`ip_visible: false`). En 0.2.1 → **PASS** («IPv4 de este nodo · 10.0.2.16»).
- Corrección: `TcpSession.wifiIpv4()` (prefiere `wlan`, sólo IPv4 privada) y una etiqueta en el tablero del nodo.

### Baja o sólo documentales (sin cambio de código)

- **D1 · Reconexión tras perder el enlace (P6).** P6 histórico reinicia la app entre rondas. D1 corta Wi-Fi, vuelve a «Volver a conexión» y reconecta sin reiniciar: **PASS en 0.2.0 y 0.2.1**. Sirve para defender «se puede restablecer la conexión».
- **D2 / D3 / D4 / D9: PASS en ambas versiones.** Desconectar desde el panel deja al nodo en automático y se reconecta; un código distinto se rechaza y luego se conecta con el correcto; los límites 10 y 90 cambian la regla automática y 9 y 91 no se envían; enviar el nodo a segundo plano cierra el enlace, el panel avisa y el nodo queda en automático.
- **D9 es una limitación declarada, no un defecto:** las sesiones viven sólo en primer plano (`onStop`). Conviene decirlo en la demostración: mantener ambas apps en primer plano.
- **P5 difiere a propósito de la guía.** La guía dice «se conectan, pero no pasa ningún dato»; la app rechaza la sesión entera («Los códigos de vinculación no coinciden.»). Es más estricto y cumple la intención; dejarlo escrito en el README como adaptación.
- **P6 difiere a propósito de la guía.** La guía pide estado seguro «apagado»; el proyecto conserva la regla de Arduino (vuelve a automático según la luz). Ya está justificado en README §Seguridad; mantener la justificación visible.
- **P7 adaptado.** La guía usa el permiso Bluetooth; el proyecto usa `POST_NOTIFICATIONS` porque no pide permisos peligrosos de red. Está identificado como adaptación; la equivalencia sigue pendiente de cotejo con el AAI.
- **P2 histórico.** La cota de 375 ms viene de `p2_timing.py` (capturas de pantalla temporizadas) y es defendible. El guion general (`adb_validate.py`) no puede confirmar 2 s porque cada volcado de interfaz tarda ~2 s; por eso ese caso sale NO EJECUTADO, tanto antes como ahora. No es un FAIL de la app.
- **Guion `adb_validate.py`:** devuelve código 1 cuando P2 sale NO EJECUTADO aunque todo lo demás pase; no lo cambié para no alterar el instrumento histórico.
- **Lint:** las 14 advertencias son 13 de textos sin recursos (`SetTextI18n`) y 1 de `allowBackup` sin `dataExtractionRules`. No afectan la preentrega; mover los textos a `strings.xml` es una mejora opcional.

## 3. Cambios de código (candidato 0.2.1)

Fuente original respaldada con hashes en `fuente-0.2.0-original/` antes de editar.

| Archivo | Cambio | Hallazgo |
| --- | --- | --- |
| `app/src/main/AndroidManifest.xml` | `android:configChanges` en la actividad | H1 |
| `MainActivity.kt` | `statusHolds` para que el estado del panel no contradiga al nodo | H2, H2b |
| `MainActivity.kt` | `notificationsBlocked`: tras la negativa definitiva el botón abre Ajustes | H3 |
| `MainActivity.kt` + `TcpSession.kt` | `wifiIpv4()` y etiqueta «IPv4 de este nodo» | H4 |
| `app/build.gradle.kts` | `versionCode 3`, `versionName "0.2.1"` | trazabilidad |

Sin dependencias nuevas, sin cambios en el protocolo ni en `BlindController.kt`; nodo 0.2.1 y panel 0.2.0 siguen siendo compatibles en el cable, pero las pruebas se hicieron con el mismo APK en ambos.

Compilación: `gradle --offline :app:assembleDebug :app:lintDebug` con el entorno del proyecto, en un directorio de compilación aparte (`app-build-0.2.1/`) para no pisar el de 0.2.0. **BUILD SUCCESSFUL**, Lint **0 errores, 14 advertencias**, `apksigner verify` correcto (certificado de depuración). Nota de entorno: Gradle falló la primera vez con «Unable to establish loopback connection»; se resolvió apuntando `TEMP`/`java.io.tmpdir` a una carpeta propia de la revisión.

## 4. Tabla P1–P7 y S1

| Caso | Resultado previo (0.2.0, histórico) | Esta revisión · 0.2.0 | Esta revisión · candidato 0.2.1 | Evidencia de esta revisión |
| --- | --- | --- | --- | --- |
| P1 | PASS | PASS | PASS | `evidence-0.2.0/20261117T020303.417147Z/` · `evidence-0.2.1/20261117T030620.956538Z/` (dirigidas: `dirigidas-0.2.1/20261117T031813.278562Z/`) |
| P2 | PASS (375 ms, `p2_timing.py`) | NO EJECUTADO (posiciones correctas; sin medición temporizada) | NO EJECUTADO (posiciones correctas; sin medición temporizada) | igual; falta Pillow para `p2_timing.py` |
| P3 | PASS | PASS | PASS | igual |
| P4 | PASS | PASS | PASS | igual |
| P5 | PASS | PASS | PASS | igual |
| P6 | PASS | PASS | PASS | igual + D1 (reconexión sin reiniciar) |
| P7 (adaptada: notificaciones) | PASS | PASS | PASS | igual + D6 |
| S1 | PASS | PASS | PASS | igual + D5 |

Pruebas dirigidas:

| Caso | 0.2.0 | 0.2.1 |
| --- | --- | --- |
| D1 reconexión tras cortar Wi-Fi, sin reiniciar | PASS | PASS |
| D2 desconectar desde el panel y reconectar | PASS | PASS |
| D3 código distinto y reintento correcto | PASS | PASS |
| D4 umbrales 10/90 y rechazo de 9/91 | PASS | PASS |
| D5 estado del panel coherente con fallo de sensor | **FAIL** | PASS |
| D6 permiso negado dos veces | **FAIL** (sin salida; ver H3) | PASS |
| D7 rotación del panel con sesión activa | **FAIL** | PASS |
| D8 nodo muestra su IPv4 | **FAIL** | PASS |
| D9 nodo a segundo plano | PASS | PASS |

Los resultados de 0.2.0 de D1, D2 y D6 vienen de una segunda y tercera corrida tras corregir errores de mi propio guion (no de la app); quedan las tres carpetas fechadas en `dirigidas-0.2.0/`.

## 5. Pendientes y siguiente paso para Martín

**Decisión de Julio y Martín:** adoptar 0.2.1 como nueva base o mantener 0.2.0. Si adoptan 0.2.1, copiar el APK candidato a `outputs` y ES2 con su nombre, y actualizar README y CONTINUIDAD (lo dejo como propuesta porque Codex los está editando):
- tabla de pruebas: agregar columna de versión y los resultados 0.2.1; mantener los de 0.2.0 como históricos;
- demostración: «el nodo muestra su IPv4 en pantalla»; «mantener ambas apps en primer plano»;
- P5 y P6: declarar explícitamente la adaptación respecto de la guía;
- P7: mencionar la salida a Ajustes tras la negativa definitiva.

**Pendientes académicos (sin cambio):** instrumento oficial del AAI, formato de evidencia de dos emuladores, equivalencia de P7, revisión docente de pasos 1 y 2, repositorio y `.txt` para el AAI.

**Para medir P2 otra vez con capturas temporizadas** hace falta instalar Pillow en el Python del equipo (`python -m pip install pillow`), que no hice por la regla de no instalar sin autorización.

**Siguiente paso más corto para Martín:** instalar el APK 0.2.1 en `LuzNodo` y `LuzPanel`, conectar leyendo la IPv4 que ahora muestra el nodo, girar el panel durante una orden manual y activar «Sensor ausente» para ver el estado coherente. Son cinco minutos y confirman los cambios con sus propios ojos antes de empezar el Hito 5.

## 6. Propuesta del Hito 5 (sólo propuesta, sin código)

**Primer cambio comprobable:** registro e inicio de sesión local en el panel, sin tocar el enlace.

- **Decisión de roles:** el rol de usuario (operador/observador) aplica sólo al **panel**; el nodo no necesita login porque simula el dispositivo. Primer usuario registrado = operador, siguientes = observador (guía §2.4 y §5.1). El código de vinculación sigue autenticando dispositivos; el login autentica personas. Son dos capas distintas y conviene explicarlo así.
- **Archivos nuevos:** `datos/UserStore.kt` (SQLiteOpenHelper, tabla `usuarios(usuario TEXT PRIMARY KEY, sal BLOB, hash BLOB, rol TEXT)`, consultas con `?`), `seguridad/PasswordHasher.kt` (PBKDF2WithHmacSHA256, sal de 16 bytes, 120 000 iteraciones, comparación con `MessageDigest.isEqual`; reutiliza la misma API que ya usa `Protocol.kt`, sin dependencias nuevas).
- **Archivos tocados:** `MainActivity.kt` (una tarjeta de acceso antes de «Conexión» cuando se elige Panel; el hash corre fuera del hilo de la interfaz; `sendCommand` y los botones exigen rol operador).
- **Pruebas:** P8 (dos cuentas: operador y observador), P9 (cinco fallos → bloqueo de 30 s), P10 (contraseña de 5 caracteres rechazada, mínimo 8). Agregar P8–P10 a `adb_validate.py` como casos nuevos sin modificar los existentes.
- **Pendiente de decisión:** si el bloqueo de 30 s debe sobrevivir a cerrar la app (la guía lo guarda en memoria; persistirlo es más seguro pero no lo pide).
