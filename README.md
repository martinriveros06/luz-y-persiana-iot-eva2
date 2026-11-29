# Luz y persiana · Entrega Final (v0.3.0)

**Asignatura:** Aplicaciones Móviles para IoT (TI3V42) · INACAP Apoquindo  
**Evaluación:** Evaluación 13 (EVA2 — Unidades 2 y 3)  
**Fecha de entrega:** 29 de noviembre de 2026 · **Versión:** `0.3.0`  
**Integrantes:** Julio Opazo · Martín Riveros

## 1. Problema y solución

En la EVA1 se diseñó un prototipo automatizado de persiana controlada por un sensor de luz ambiental (LDR) y operada a distancia mediante un segundo microcontrolador por Bluetooth clásico (`HC-05`). El problema en esta etapa consiste en reemplazar ese segundo microcontrolador por una **aplicación Android en Kotlin** que permita monitorear la luz relativa en tiempo real, almacenar y consultar el historial de lecturas, modificar el umbral de activación y operar la persiana de forma manual o automática bajo un esquema seguro acorde a la norma **ISO 27400**.

De acuerdo con la indicación docente para esta entrega, el sistema se ejecuta y valida íntegramente en simulación mediante dos instancias Android con el mismo APK: una cumple el rol de **Nodo** (sensor LDR simulado + lógica automática de persiana) y la otra actúa como **Panel** de monitoreo y control.

    +-----------------------------+         TCP :5050 (AES-256-GCM)        +-----------------------------+
    |       Emulador Nodo         | <====================================> |       Emulador Panel        |
    |  - LDR simulado (0-100 %)   |   Handshake MIO3 + codigo 6 digitos    |  - Login y roles (SQLite)   |
    |  - Falla sensor / cierre    |   Lecturas, comandos y ACK/REJ         |  - Monitoreo y mando        |
    |  - Persiana (0° / 90°)      |                                        |  - Historial cada 2 s       |
    +-----------------------------+                                        +-----------------------------+

## 2. Herramientas, bibliotecas y justificación

| Elemento | Elección | Por qué se eligió |
| --- | --- | --- |
| **Lenguaje e IDE** | Kotlin + Android Studio + Gradle 8.13 (JDK 17) | Estándar oficial de Android exigido por la asignatura; permite tipado seguro y corrutinas/hilos nativos sin sobrecarga. |
| **Bibliotecas externas** | **0 dependencias externas** (solo SDK estándar de Android y `javax.crypto`) | Elimina riesgos de cadena de suministro, reduce el tamaño del APK (`~941 KB`), evita conflictos de versiones y asegura compilación reproducible sin descargas adicionales. |
| **Autenticación y datos** | **SQLite local** (`SQLiteOpenHelper`, base `monitoriot.db`) | Se eligió frente a Firebase Authentication o API + MySQL porque el prototipo opera en **red local aislada sin dependencia de internet ni servidores externos**, manteniendo disponibilidad offline total y control directo sobre el esquema y el hashing PBKDF2. |
| **Entorno y pruebas** | Android SDK 36, Build Tools 35.0.0, Emulator API 36, ADB y scripts en `validacion/` | Permite validar dos dispositivos Android simultáneos y automatizar pruebas de regresión y latencia (P2). |

### Compatibilidad con versiones de Android
La aplicación utiliza exclusivamente APIs estándar de Android (sin dependencias ni componentes obsoletos), gestiona permisos de notificaciones en tiempo de ejecución (`POST_NOTIFICATIONS` en Android 13+) y fue validada en dos instancias independientes de emulador Android (API 36).

## 3. Conexión inalámbrica elegida y justificación

Se eligió **Wi-Fi local sobre TCP (puerto `5050`)** con canal cifrado propio en reemplazo de Bluetooth clásico (`HC-05`) y frente a BLE o MQTT:

- **Distancia:** cubre el alcance completo de una vivienda u oficina mediante la red Wi-Fi local (10–30 m en interiores), superando la limitación de corta distancia de Bluetooth/BLE.
- **Estabilidad:** TCP ofrece entrega ordenada y detección inmediata de cortes de enlace mediante latidos (`Heartbeat`), logrando en la prueba P2 latencias reales de **250–281 ms** (muy por debajo del límite de 2 s). Además, los emuladores Android no soportan Bluetooth clásico (SPP), por lo que Wi-Fi/TCP permite validación bidireccional real en simulación.
- **Consumo:** se optimiza mediante tramas binarias compactas (1 a 7 bytes útiles) y muestreo controlado cada 2 segundos en historial, evitando la sobrecarga de mantener un broker MQTT o polling HTTP constante.

## 4. Formato de los mensajes (`Protocol.kt`)

### Handshake y trama cifrada
1. Al conectar por TCP en el puerto `5050`, cada extremo envía cabecera de protocolo `0x4D494F33` (`MIO3`, 4 B), rol (`1` = `NODE`, `2` = `PANEL`, 1 B) y un desafío aleatorio de 16 B (`SecureRandom`).
2. Ambos derivan una clave simétrica **AES-256** a partir del código de vinculación de 6 dígitos y la sal combinada `challenge_nodo || challenge_panel` (32 B) usando **PBKDF2-HMAC-SHA256** (120.000 iteraciones).
3. Cada trama viaja como `[longitud: 4 B (rango 17..23)] + [payload cifrado AES-256-GCM + tag de integridad de 16 B]`, usando un nonce secuencial de 12 B (`roleId 4 B || contador 8 B`) que impide ataques de repetición.

### Tipos de payload descifrado

| ID | Mensaje | Largo | Bytes |
| --- | --- | --- | --- |
| `1` | `Ready` | 1 B | `[0x01]` — Confirmación de enlace autenticado. |
| `2` | `Heartbeat` | 1 B | `[0x02]` — Verificación de enlace activo. |
| `3` | `Reading` | 5 B | `[0x03, sample, threshold, automatic, open]` — Lectura periódica del nodo. |
| `4` | `Command` | 3 B | `[0x04, cmdType, cmdValue]` — Comando enviado por usuario `operador`. |
| `5` | `Confirmed` | 7 B | `[0x05, cmdType, cmdValue, sample, threshold, automatic, open]` — Confirmación (ACK) con estado resultante. |
| `6` | `Rejected` | 7 B | `[0x06, cmdType, cmdValue, sample, threshold, automatic, open]` — Rechazo con estado actual. |

- **Valores de estado (`BlindState`):** `sample` (`0..100` % válido, `101` = sensor ausente, `102` = lectura inválida), `threshold` (`10..90` %), `automatic` (`0` manual / `1` automático), `open` (`0` cerrada 0° / `1` abierta 90°).
- **Valores de comando (`BlindCommand`):** `cmdType = 1` (Manual: `0` cerrar, `1` abrir), `cmdType = 2` (Volver a automático: `0`), `cmdType = 3` (Cambiar umbral: `10..90` %).

### Ejemplo concreto de lectura (`Reading`)
Luz medida `20 %` (`0x14`), umbral `50 %` (`0x32`), modo automático (`0x01`), persiana abierta `90°` (`0x01`):

    Payload en claro (5 B):   03 14 32 01 01
    Trama en red (25 B):      00 00 00 15  |  <5 B cifrados AES-256-GCM>  |  <16 B tag autenticacion>

### Ejemplo concreto de comando (`Command`) y confirmación (`Confirmed`)
Cambiar umbral a `60 %` (`0x3C`) y respuesta del nodo con luz actual en `20 %` (`0x14`):

    Comando en claro (3 B):        04 03 3C
    Confirmacion en claro (7 B):   05 03 3C 14 3C 01 01   (ACK umbral 60 %, luz 20 %, automatico, abierta)

## 5. Medidas de seguridad (norma ISO 27400) y ubicación en el código

| Medida ISO 27400 | Implementación | Ubicación exacta en el código |
| --- | --- | --- |
| **Credenciales sin texto plano** | Mínimo 8 caracteres; derivación **PBKDF2-HMAC-SHA256** con sal aleatoria de 16 B y hash de 32 B guardados en columnas `BLOB`, verificación en tiempo constante (`MessageDigest.isEqual`). | `proyecto/app/src/main/kotlin/cl/inacap/monitoriot/seguridad/PasswordHasher.kt` y `datos/LocalDatabase.kt` (tabla `usuarios`). |
| **Control de acceso y roles** | Sin sesión iniciada no se muestra ni la conexión ni el panel; el primer usuario es `operador` y los posteriores `observador` (botones de mando deshabilitados). | `proyecto/app/src/main/kotlin/cl/inacap/monitoriot/MainActivity.kt` y `datos/LocalDatabase.kt` (`UserRole`, registro y autenticación). |
| **Protección contra fuerza bruta** | Bloqueo temporal de **30 segundos** tras 5 intentos fallidos consecutivos y borrado automático del campo de contraseña en cada fallo. | `proyecto/app/src/main/kotlin/cl/inacap/monitoriot/MainActivity.kt` y `datos/LocalDatabase.kt`. |
| **Confidencialidad, integridad y anti-repetición en tránsito** | Código de vinculación de 6 dígitos, handshake `MIO3`, cifrado autenticado **AES-256-GCM** (tag 128 bits) y nonces secuenciales independientes por dirección. | `proyecto/app/src/main/kotlin/cl/inacap/monitoriot/Protocol.kt` (`SecureChannel.open`, `deriveKey`, `send`, `receive`, `cipher`). |
| **Validación estricta de tramas e invariantes** | Se rechaza cualquier longitud fuera de `17..23` B, umbrales fuera de `10..90`, comandos inválidos o estados inconsistentes del sensor. | `proyecto/app/src/main/kotlin/cl/inacap/monitoriot/Protocol.kt` (`decode`, `decodeState`, `decodeCommand`). |
| **Endurecimiento de plataforma y datos locales** | Bloqueo de tráfico sin cifrar (`usesCleartextTraffic="false"`) y de respaldos no autorizados (`allowBackup="false"`). | `proyecto/app/src/main/AndroidManifest.xml`. |

## 6. Plan de contingencia y análisis de consumo de energía

### Plan de contingencia y almacenamiento local
- **Falla o ausencia del sensor:** ante estado `Missing` (`101`) o `Invalid` (`102`), el nodo fuerza automáticamente **cierre seguro** de la persiana (`0°`, modo automático) e informa al panel con alerta visual y notificación (verificado en prueba `S1`).
- **Caída de conexión:** el nodo mantiene su operación autónoma local según el último umbral válido; el panel notifica la desconexión en pantalla y conserva intacto en SQLite todo el historial previamente registrado (guardado cada 2 s) para consulta offline y al reiniciar la app (verificado en `P13`).

### Análisis de consumo de energía
- **Dispositivo móvil (Panel):** el uso de tramas binarias mínimas (1–7 B) sobre un único socket TCP persistente sin polling HTTP repetitivo ni librerías pesadas en segundo plano reduce los despertares de la radio Wi-Fi y el consumo de CPU. El costo de `PBKDF2` solo se ejecuta puntualmente durante el inicio de sesión y el handshake inicial.
- **Nodo / Sensor IoT:** en hardware físico equivalente (ESP32 + LDR + servomotor SG90), el mayor consumo ocurre durante la activación del servomotor (~100–250 mA en movimiento) y la transmisión Wi-Fi activa (~80–160 mA), mientras el divisor resistivo del LDR consume < 1 mA. Mantener el control automático local con umbral evita movimientos innecesarios del actuador y permite reducir el tráfico de radio a lecturas compactas.

## 7. Contenido del repositorio y pruebas

| Archivo o carpeta | Descripción |
| --- | --- |
| [proyecto/](proyecto/) | Proyecto Android Studio completo en Kotlin/Gradle (compila sin errores). |
| [Luz-y-persiana-0.3.0-debug.apk](Luz-y-persiana-0.3.0-debug.apk) | APK `0.3.0` (`SHA-256: fcde4aa9ccf2fc18ddc25c71397af9ff8db4fe1a584353278a284065d5142287`). |
| [evidencias/0.3.0/](evidencias/0.3.0/) | Capturas de las pruebas P8–P14 (hitos 5–8). |
| [evidencias/](evidencias/) | Evidencias previas de regresión (`0.2.1`), medición P2, pruebas dirigidas (D1–D9) e histórico `0.2.0`. |
| [validacion/](validacion/) | Guiones ADB de apoyo para pruebas automatizadas. |

### Tabla de pruebas (v0.3.0)

| Caso | Qué valida | Resultado | Evidencia |
| --- | --- | --- | --- |
| **Compilación y Lint** | `:app:assembleDebug` y `:app:lintDebug` con 0 errores. | PASS | `evidencias/revision/` |
| **P1–P7, S1, D1–D9** | Enlace, latencia P2 (250–281 ms <= 2 s), comandos, notificaciones, falla de sensor y cierre seguro. | PASS | `evidencias/medicion-P2/` · `evidencias/revision/` |
| **P8** | Primer usuario `admin` (`operador`) y segundo `visita` (`observador`). | PASS | [P8-operador.png](evidencias/0.3.0/P8-operador.png) · [P8-observador.png](evidencias/0.3.0/P8-observador.png) |
| **P9** | Bloqueo temporal de 30 s tras 5 intentos fallidos de login. | PASS | [P9-bloqueo-30s.png](evidencias/0.3.0/P9-bloqueo-30s.png) |
| **P10** | Rechazo de contraseña menor a 8 caracteres (`12345`). | PASS | [P10-contrasena-corta.png](evidencias/0.3.0/P10-contrasena-corta.png) |
| **P11** | Usuario `observador` conectado en vivo (`20 %`, abierta `90°`) con controles deshabilitados. | PASS | [P11-observador-panel.png](evidencias/0.3.0/P11-observador-panel.png) · [P11-observador-nodo.png](evidencias/0.3.0/P11-observador-nodo.png) |
| **P12** | Guardado continuo de historial cada 2 s con cambios de luz (`20–26 %` abierta y `72 %` cerrada). | PASS | [P12-historial.png](evidencias/0.3.0/P12-historial.png) |
| **P13** | Persistencia de usuarios e historial (`79` lecturas) tras forzar cierre y reabrir sin nodo conectado. | PASS | [P13-persistencia.png](evidencias/0.3.0/P13-persistencia.png) |
| **P14** | Verificación directa en `monitoriot.db`: tabla `usuarios` solo almacena `sal` (16 B) y `hash` (32 B). | PASS | [P14-credenciales-sqlite.png](evidencias/0.3.0/P14-credenciales-sqlite.png) |

## 8. Compilación y demostración

1. Clona el repositorio y abre `proyecto/` en Android Studio, o compila desde consola con `gradle :app:assembleDebug :app:lintDebug` (SDK 36, JDK 17).
2. Inicia dos emuladores Android (API 36) e instala `Luz-y-persiana-0.3.0-debug.apk` en ambos:
   - `adb -s <serial-nodo> install -r Luz-y-persiana-0.3.0-debug.apk`
   - `adb -s <serial-panel> install -r Luz-y-persiana-0.3.0-debug.apk`
3. Si los emuladores corren en redes virtuales aisladas (`10.0.2.15`), crea el puente al puerto `5050` del nodo y conecta desde el panel a `10.0.2.2`:
   - `adb -s <serial-nodo> forward tcp:5050 tcp:5050`
4. En **Panel**, registra el primer usuario (`operador`, >= 8 caracteres) y opcionalmente un segundo (`observador`). En **Nodo**, ingresa un código de 6 dígitos y pulsa **Esperar al panel**. Vincula el **Panel** con la IPv4 del nodo (o `10.0.2.2`) y el mismo código para demostrar lectura en vivo, mando manual/automático, historial y persistencia tras reiniciar la app.