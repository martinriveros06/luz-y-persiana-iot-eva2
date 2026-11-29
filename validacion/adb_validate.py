"""Run the formative app's UI checks on two dedicated Android emulators."""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
from hashlib import file_digest
from ipaddress import IPv4Address
import json
from pathlib import Path
import re
from secrets import randbelow
import subprocess
import sys
import time
from xml.etree import ElementTree


APP = "cl.inacap.monitoriot"
ACTIVITY = f"{APP}/.MainActivity"
NOTIFICATION_PERMISSION = "android.permission.POST_NOTIFICATIONS"
CASES = ("P1", "P2", "P3", "P4", "P5", "P6", "P7", "S1")
BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
IPV4 = re.compile(r"\binet ([\d.]+)/")
NOTIFICATION_RECORD = re.compile(r"^[ \t]*NotificationRecord\(", re.MULTILINE)
ANR_TITLE = re.compile(r"isn['’]t responding|is not responding|keeps stopping|no responde|sigue fallando|ha dejado de funcionar", re.IGNORECASE)
FIELD_LABELS = {
    "6 dígitos iguales en ambas instancias": "Código de vinculación",
    "Ejemplo: 10.0.2.16": "IPv4 local del nodo",
    "10 a 90 %": "Nuevo umbral",
}


class Unavailable(Exception):
    """The test environment or observer could not establish the requested result."""


def timestamp() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def require(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def wait_for(probe, timeout: float, message: str):
    deadline = time.monotonic() + timeout
    while True:
        result = probe()
        if result is not None and result is not False:
            return result
        if time.monotonic() >= deadline:
            raise AssertionError(message)
        time.sleep(0.12)


def bounds(node: ElementTree.Element) -> tuple[int, int, int, int]:
    match = BOUNDS.fullmatch(node.get("bounds", ""))
    if match is None:
        raise Unavailable("Un elemento visible no tiene coordenadas utilizables.")
    return tuple(map(int, match.groups()))


def select_text(label: str):
    return lambda n: n.get("text") == label


def select_class(name: str):
    return lambda n: n.get("class") == name


def check_interruption(nodes: list[ElementTree.Element], serial: str) -> None:
    for node in nodes:
        title = node.get("text", "")
        package = node.get("package", "")
        if package not in ("android", "com.android.systemui") or not ANR_TITLE.search(title):
            continue
        if "luz y persiana" in title.casefold() or APP in title.casefold():
            raise AssertionError(f"{serial}: Android mostró un error de la app: {title}.")
        raise Unavailable(f"{serial}: un aviso del sistema bloqueó la prueba: {title}.")


def android_notifications(raw: str) -> dict[int, dict]:
    """Read app-only record IDs, timestamps and visible title/body from dumpsys."""
    records = {}
    active = re.search(r"(?ms)^  Notification List:\r?\n(.*?)(?=^  \S|\Z)", raw)
    if active is None:
        return records
    contents = active[1]
    starts = [m.start() for m in NOTIFICATION_RECORD.finditer(contents)]
    for start, end in zip(starts, starts[1:] + [len(contents)]):
        block = contents[start:end]
        first_line = block.splitlines()[0]
        app_match = re.search(r"\bpkg=" + re.escape(APP) + r"(?:\s|[,\)])", first_line)
        if app_match is None:
            continue
        identity = re.search(r"\bid=(\d+)\b", first_line)
        update = re.search(r"\bmUpdateTimeMs=(\d+)\b", block)
        if identity is None or update is None:
            continue
        content = {}
        for key in ("title", "text"):
            line = re.search(rf"(?m)^\s*android\.{key}=(?:String\s*\()?([^\n]*?)\)?\s*$", block)
            if line:
                content[key] = line[1]
        records.setdefault(int(identity[1]), {"updated_ms": int(update[1]), **content})
    return records


class Android:
    def __init__(self, adb: str, serial: str):
        if not re.fullmatch(r"emulator-\d+", serial):
            raise Unavailable(f"Serial no admitido: {serial}. Usa un emulador dedicado de Android.")
        self.adb = adb
        self.serial = serial
        self.xml_file = f"/data/local/tmp/codex-persiana-{int(time.time() * 1000)}.xml"
        self.slider_positions: dict[int, int] = {}
        self.info: dict = {}

    def execute(self, *args: str, timeout: float = 12, allow_error: bool = False) -> bytes:
        label = " ".join(args[:3] if args[:2] == ("shell", "input") else args[:2])
        for attempt in range(4):
            try:
                process = subprocess.run([self.adb, "-s", self.serial, *args], capture_output=True, timeout=timeout)
            except (OSError, subprocess.TimeoutExpired) as exc:
                raise Unavailable(f"{self.serial}: no se completó ADB {label}.") from exc
            # ADB refuses to dispatch a command when the emulator transport is offline.
            if process.returncode == 0 or b"device offline" not in process.stderr.lower() or attempt == 3:
                break
            time.sleep(0.75)
        if process.returncode and not allow_error:
            problem = (process.stderr or process.stdout).decode("utf-8", errors="replace").strip()
            # Keep the diagnostic line, with no input values or pairing codes.
            diagnostic = re.sub(r"\b\d{6}\b", "<código>", problem.splitlines()[0]) if problem else ""
            suffix = f" {diagnostic[:150]}" if diagnostic else ""
            raise Unavailable(f"{self.serial}: ADB {label} devolvió {process.returncode}.{suffix}")
        return process.stdout

    def shell(self, *args: str, **kwargs) -> str:
        return self.execute("shell", *args, **kwargs).decode("utf-8", errors="replace").strip()

    def preflight(self) -> None:
        state = self.execute("get-state").decode().strip()
        if state != "device" or self.shell("getprop", "sys.boot_completed") != "1":
            raise Unavailable(f"{self.serial} aún no está listo para ejecutar comandos.")
        self.info = {
            "serial": self.serial,
            "avd": self.shell("getprop", "ro.boot.qemu.avd_name"),
            "product": self.shell("getprop", "ro.product.model"),
            "android": self.shell("getprop", "ro.build.version.release"),
            "sdk": self.shell("getprop", "ro.build.version.sdk"),
        }

    def install(self, apk: Path | None) -> None:
        installed = self.shell("pm", "path", APP, allow_error=True)
        if apk is not None:
            with apk.open("rb") as file:
                local_hash = file_digest(file, "sha256").hexdigest()
            match = re.fullmatch(r"package:(/[A-Za-z0-9_./+=~-]+\.apk)", installed)
            digest = self.shell("sha256sum", match[1], allow_error=True).split() if match else []
            if not digest or digest[0].lower() != local_hash:
                response = self.execute("install", "-r", str(apk), timeout=90).decode(errors="replace")
                if "Success" not in response:
                    raise Unavailable(f"{self.serial}: adb install no informó Success.")
                installed = self.shell("pm", "path", APP, allow_error=True)
        if not installed.startswith("package:"):
            raise Unavailable(f"{self.serial}: no está instalada la aplicación {APP}.")
        raw = self.shell("dumpsys", "package", APP)
        version = re.search(r"\bversionName=(\S+)", raw)
        self.info["app_version"] = version[1] if version else None

    def wifi_ip(self) -> str | None:
        match = IPV4.search(self.shell("ip", "-4", "addr", "show", "dev", "wlan0", allow_error=True))
        return match[1] if match else None

    def hierarchy(self) -> list[ElementTree.Element]:
        for _ in range(2):
            observed = self.shell("uiautomator", "dump", "--compressed", self.xml_file, allow_error=True)
            if "dumped to" in observed:
                break
            time.sleep(0.3)
        if "dumped to" not in observed:
            raise Unavailable(f"{self.serial}: uiautomator no pudo observar una pantalla estable.")
        xml = self.execute("exec-out", "cat", self.xml_file)
        try:
            nodes = list(ElementTree.fromstring(xml).iter("node"))
        except ElementTree.ParseError as exc:
            raise Unavailable(f"{self.serial}: la jerarquía de Android no es XML válido.") from exc
        check_interruption(nodes, self.serial)
        return nodes

    def app_nodes(self) -> list[ElementTree.Element]:
        return [n for n in self.hierarchy() if n.get("package") == APP]

    def texts(self) -> set[str]:
        return {n.get("text", "") for n in self.app_nodes()}

    def wait_texts(self, *text: str, timeout: float = 10) -> set[str]:
        expected = set(text)
        return wait_for(
            lambda: current if expected.issubset(current := self.texts()) else None,
            timeout,
            f"{self.serial}: no se observaron todos estos textos: {', '.join(text)}.",
        )

    def tap(self, x: int, y: int) -> None:
        self.shell("input", "tap", str(x), str(y))

    def tap_element(self, node: ElementTree.Element) -> None:
        left, top, right, bottom = bounds(node)
        require(right > left and bottom > top, f"{self.serial}: control sin área visible.")
        self.tap((left + right) // 2, (top + bottom) // 2)

    def swipe(self, nodes: list[ElementTree.Element], down_page: bool) -> None:
        regions = [bounds(n) for n in nodes if BOUNDS.fullmatch(n.get("bounds", ""))]
        if not regions:
            raise Unavailable(f"{self.serial}: faltan límites para desplazar la pantalla.")
        left, top, right, bottom = max(regions, key=lambda r: (r[2] - r[0]) * (r[3] - r[1]))
        x = (left + right) // 2
        a = top + round((bottom - top) * 0.76)
        b = top + round((bottom - top) * 0.32)
        start, end = (a, b) if down_page else (b, a)
        self.shell("input", "swipe", str(x), str(start), str(x), str(end), "270")

    def locate(self, selector, *, scroll: bool = True, all_packages: bool = False, description: str = "control"):
        for direction in (None, True, True, True, False, False, False) if scroll else (None,):
            nodes = self.hierarchy()
            if direction is not None:
                self.swipe(nodes, direction)
                nodes = self.hierarchy()
            match = next((n for n in nodes if (all_packages or n.get("package") == APP) and selector(n)), None)
            if match is not None:
                return match
        raise AssertionError(f"{self.serial}: no apareció {description} en pantalla.")

    def top(self) -> None:
        self.swipe(self.hierarchy(), False)
        self.swipe(self.hierarchy(), False)

    def button(self, label: str) -> ElementTree.Element:
        return self.locate(select_text(label), description=label)

    def click(self, label: str) -> None:
        element = self.button(label)
        require(element.get("enabled") == "true", f"{self.serial}: {label} está deshabilitado.")
        self.tap_element(element)

    def input(self, hint: str, value: str) -> None:
        label = self.locate(select_text(FIELD_LABELS[hint]), description=FIELD_LABELS[hint])
        label_bottom = bounds(label)[3]
        candidates = [node for node in self.app_nodes() if node.get("class") == "android.widget.EditText"]
        explicit = next((node for node in candidates if hint in (node.get("text"), node.get("hint"))), None)
        if explicit is None:
            following = [node for node in candidates if bounds(node)[1] >= label_bottom - 4]
            if not following:
                raise Unavailable(f"{self.serial}: no se observó un campo junto a {FIELD_LABELS[hint]}.")
            explicit = min(following, key=lambda node: bounds(node)[1])
        self.tap_element(explicit)
        previous = explicit.get("text", "")
        if previous and previous not in (hint, explicit.get("hint")):
            self.shell("input", "keyevent", "123", *("67",) * min(len(previous), 16))
        self.shell("input", "text", value)
        if re.search(r"\bmInputShown=true\b", self.shell("dumpsys", "input_method", allow_error=True)):
            self.shell("input", "keyevent", "4")

    def reset_app(self) -> None:
        self.shell("am", "force-stop", APP)
        status = self.shell("am", "start", "-W", "-n", ACTIVITY, timeout=20)
        if "Error:" in status:
            raise Unavailable(f"{self.serial}: no se pudo abrir la actividad principal.")
        try:
            self.wait_texts("Luz y persiana", "Conexión", timeout=18)
        except AssertionError:
            nodes = self.hierarchy()
            if not any(n.get("package") == APP for n in nodes):
                raise Unavailable(f"{self.serial}: la pantalla de otro componente Android impidió abrir la app.") from None
            raise

    def notification_state(self) -> bool | None:
        raw = self.shell("dumpsys", "package", APP)
        match = re.search(r"android\.permission\.POST_NOTIFICATIONS:\s+granted=(true|false)", raw)
        return None if match is None else match[1] == "true"

    def grant_notifications(self) -> None:
        if int(self.info["sdk"]) >= 33 and self.notification_state() is not True:
            self.shell("pm", "grant", APP, NOTIFICATION_PERMISSION)

    def request_and_deny_notifications(self) -> None:
        if int(self.info["sdk"]) < 33:
            raise Unavailable("P7 requiere Android 13 o posterior.")
        if self.notification_state() is True:
            self.shell("pm", "revoke", APP, NOTIFICATION_PERMISSION)
        self.shell("pm", "clear-permission-flags", APP, NOTIFICATION_PERMISSION, "user-set", "user-fixed")
        self.reset_app()
        self.click("Habilitar notificaciones")
        deny = wait_for(
            lambda: next((n for n in self.hierarchy() if n.get("resource-id", "").endswith(":id/permission_deny_button")), None),
            10,
            f"{self.serial}: Android no mostró el botón de denegar notificaciones.",
        )
        self.tap_element(deny)
        if self.notification_state() is None:
            raise Unavailable("Android no expuso el estado del permiso por dumpsys.")
        require(self.notification_state() is False, "El permiso de notificaciones quedó concedido en P7.")

    def notifications(self) -> dict[int, dict]:
        report = self.shell("dumpsys", "notification", "--noredact", "--package", APP, timeout=15)
        if "Permission Denial" in report:
            raise Unavailable(f"{self.serial}: Android no permitió observar los avisos por ADB.")
        return android_notifications(report)

    def screenshot(self, path: Path) -> None:
        data = self.execute("exec-out", "screencap", "-p")
        if not data.startswith(b"\x89PNG\r\n\x1a\n"):
            raise Unavailable(f"{self.serial}: ADB no produjo una captura PNG.")
        path.write_bytes(data)

    def slider_position(self, percent: int) -> tuple[int, int]:
        slider = self.locate(select_class("android.widget.SeekBar"), description="deslizador LDR")
        left, top, right, bottom = bounds(slider)
        lower, upper = left + 1, right - 1
        y = (top + bottom) // 2
        if percent in self.slider_positions:
            return left + self.slider_positions[percent], y
        densities = re.findall(r"density:\s*(\d+)", self.shell("wm", "density", allow_error=True))
        padding = round(16 * int(densities[-1]) / 160) if densities else 0
        x = min(upper, max(lower, left + padding + round((right - left - 2 * padding) * percent / 100)))
        for _ in range(14):
            self.tap(x, y)
            time.sleep(0.2)
            amounts = [n.get("text", "") for n in self.app_nodes() if re.fullmatch(r"\d{1,3} %", n.get("text", ""))]
            if len(amounts) != 1:
                raise Unavailable(f"{self.serial}: no se pudo leer el porcentaje del deslizador.")
            actual = int(amounts[0].split()[0])
            if actual == percent:
                self.slider_positions[percent] = x - left
                return x, y
            if actual < percent:
                lower = x + 1
            else:
                upper = x - 1
            if lower > upper:
                break
            x = (lower + upper) // 2
        raise Unavailable(f"{self.serial}: el deslizador no pudo alcanzar exactamente {percent} %.")

    def sensor(self, option: str) -> None:
        self.tap_element(self.locate(select_class("android.widget.Spinner"), description="selector de sensor"))
        self.tap_element(self.locate(select_text(option), scroll=False, all_packages=True, description=option))

    def cleanup(self) -> None:
        try:
            self.shell("rm", "-f", self.xml_file, allow_error=True)
        except Unavailable:
            pass


class Tests:
    def __init__(self, node: Android, panel: Android, node_ip: str, path: Path):
        self.node = node
        self.panel = panel
        self.node_ip = node_ip
        self.path = path
        self.case = ""
        self.notes: list[dict] = []

    def observe(self, label: str, value) -> None:
        self.notes.append({"observed_at_utc": timestamp(), "assertion": label, "value": value})

    def screen(self, label: str, *devices: Android) -> None:
        for device in devices or (self.node, self.panel):
            role = "nodo" if device is self.node else "panel"
            filename = f"{self.case}-{label}-{role}.png"
            device.screenshot(self.path / filename)
            self.observe("captura", {"file": filename, "device": device.serial})

    def shade(self, label: str, device: Android) -> None:
        try:
            device.shell("cmd", "statusbar", "expand-notifications")
            time.sleep(0.40)
            self.screen(label, device)
        except Unavailable as exc:
            self.observe("captura de notificaciones no disponible", str(exc))
        finally:
            device.shell("cmd", "statusbar", "collapse", allow_error=True)

    def prepare(self, *, allow_panel_notifications: bool = True) -> None:
        self.node.slider_positions.clear()
        self.node.grant_notifications()
        self.node.reset_app()
        if allow_panel_notifications:
            self.panel.grant_notifications()
            self.panel.reset_app()

    def connect(self, *, correct_code: bool = True) -> None:
        code = randbelow(1_000_000)
        other_code = code if correct_code else (code + 1) % 1_000_000
        self.node.input("6 dígitos iguales en ambas instancias", f"{code:06d}")
        self.node.click("Esperar al panel")
        self.node.wait_texts("Nodo listo. Puerto local 5050.")
        self.panel.click("Panel")
        self.panel.input("6 dígitos iguales en ambas instancias", f"{other_code:06d}")
        self.panel.input("Ejemplo: 10.0.2.16", self.node_ip)
        self.panel.click("Conectar al nodo")
        if correct_code:
            self.node.wait_texts("Conectado por Wi-Fi local", "Nodo IoT")
            self.panel.wait_texts("Conectado por Wi-Fi local", "Panel de control", "50 %")

    def baseline(self) -> None:
        self.prepare()
        self.connect()

    def set_light(self, percent: int) -> float:
        x, y = self.node.slider_position(percent)
        start = time.monotonic()
        self.node.tap(x, y)
        return start

    def panel_state(self, percent: int, open_: bool, *, mode: str = "automático") -> set[str]:
        position = "abierta (90°)" if open_ else "cerrada (0°)"
        return self.panel.wait_texts(f"{percent} %", f"Persiana · {position}", f"Modo · {mode}")

    def notification(self, device: Android, identity: int, *, newer_than: int = 0, title: str | None = None) -> dict:
        def fresh():
            record = device.notifications().get(identity)
            return record if record and record["updated_ms"] > newer_than else None

        result = wait_for(fresh, 8, f"{device.serial}: no se observó un aviso nuevo con ID {identity}.")
        if title is not None:
            if "title" not in result:
                raise Unavailable(f"Android no expuso el título del aviso {identity}.")
            require(result["title"] == title, f"Aviso {identity}: se observó {result['title']!r}, esperado {title!r}.")
        self.observe("notificación", {"device": device.serial, "id": identity, **result})
        return result

    def command(self, label: str, expected: str, *state: str, check_notification: bool = False) -> None:
        last = self.node.notifications().get(1, {}).get("updated_ms", 0) if check_notification else 0
        self.panel.click(label)
        self.panel.top()
        self.panel.wait_texts(f"Confirmado: {expected}", *state)
        self.observe("confirmación", {"command": expected, "panel": list(state)})
        if check_notification:
            notice = self.notification(self.node, 1, newer_than=last, title="Comando aplicado")
            if "text" not in notice:
                raise Unavailable("Android no expuso el cuerpo del aviso de comando.")
            require(notice["text"] == expected, f"El aviso del nodo no confirma {expected!r}.")

    def threshold(self, percent: int) -> None:
        self.panel.input("10 a 90 %", str(percent))
        self.command("Cambiar umbral", f"umbral al {percent} %", f"Umbral · {percent} %")

    def P1(self) -> None:
        self.baseline()
        self.observe("enlace activo", {"devices": [self.node.serial, self.panel.serial], "ui": "Conectado por Wi-Fi local"})
        self.screen("conectados")

    def P2(self) -> None:
        self.baseline()
        for percent in (46, 50):
            self.node.slider_position(percent)
        self.set_light(50)
        self.panel_state(50, False)
        upper_bounds = []
        for percent, opened in ((46, True), (50, False)):
            start = self.set_light(percent)
            action_returned = time.monotonic()
            position = "abierta (90°)" if opened else "cerrada (0°)"
            expected = {f"{percent} %", f"Persiana · {position}", "Modo · automático"}
            unsuccessful_probe = None

            def observe_panel():
                nonlocal unsuccessful_probe
                probe_started = time.monotonic()
                current = self.panel.texts()
                if expected.issubset(current):
                    return probe_started
                unsuccessful_probe = probe_started
                return None

            positive_probe = wait_for(observe_panel, 10, f"No se observó luz {percent} % y persiana {position} en el panel.")
            duration = time.monotonic() - start
            upper_bounds.append(duration)
            self.observe("recepción y posición automática", {
                "light_percent": percent, "open": opened, "observed_upper_bound_ms": round(duration * 1000),
                "adb_tap_returned_ms": round((action_returned - start) * 1000),
                "positive_probe_started_ms": round((positive_probe - start) * 1000),
                "previous_negative_probe_started_ms": None if unsuccessful_probe is None else round((unsuccessful_probe - start) * 1000),
                "includes": "envío ADB de la acción y volcado de la interfaz del panel",
            })
            self.screen(f"luz-{percent}")
        if any(duration > 2 for duration in upper_bounds):
            raise Unavailable("Posiciones observadas. El muestreo por ADB no permite confirmar el límite de dos segundos.")

    def P3(self) -> None:
        self.baseline()
        for percent in (46, 50):
            self.node.slider_position(percent)
        self.set_light(50)
        self.panel_state(50, False)
        baseline = self.panel.notifications().get(2, {}).get("updated_ms", 0)
        self.set_light(46)
        self.panel_state(46, True)
        first = self.notification(self.panel, 2, newer_than=baseline, title="Luz bajo el umbral")
        time.sleep(3.2)
        self.panel_state(46, True)
        after = self.panel.notifications().get(2, {}).get("updated_ms")
        require(after == first["updated_ms"], "La notificación cambió mientras la luz seguía bajo el umbral.")
        self.observe("sin nueva publicación en el intervalo sostenido", {"updated_ms": after, "minimum_seconds": 3.2})
        self.set_light(50)
        self.panel_state(50, False)
        self.set_light(46)
        self.panel_state(46, True)
        self.notification(self.panel, 2, newer_than=first["updated_ms"], title="Luz bajo el umbral")
        self.screen("alerta-rearmada")
        self.shade("aviso", self.panel)

    def P4(self) -> None:
        self.baseline()
        self.set_light(70)
        self.panel_state(70, False)
        self.command("Abrir", "abrir persiana", "Persiana · abierta (90°)", check_notification=True)
        self.screen("abrir-confirmado")
        self.command("Cerrar", "cerrar persiana", "Persiana · cerrada (0°)", check_notification=True)
        self.screen("cerrar-confirmado")
        self.shade("comando-nodo", self.node)
        for percent in (10, 90, 50):
            self.threshold(percent)
        self.command("Volver a automático", "modo automático", "Modo · automático", "Persiana · cerrada (0°)")
        self.screen("automatico-confirmado")

    def P5(self) -> None:
        self.prepare()
        self.connect(correct_code=False)
        terminal = {
            "Los códigos de vinculación no coinciden.",
            "Conexión interrumpida. Revisa la red local, la dirección del nodo y el código.",
        }
        node, panel = [wait_for(
            lambda: current if terminal.intersection(current := device.texts()) else None,
            22,
            f"{device.serial}: no se observó un rechazo de la sesión.",
        ) for device in (self.node, self.panel)]
        require("Los códigos de vinculación no coinciden." in node | panel, "No se observó el rechazo explícito de códigos distintos.")
        require("Conectado por Wi-Fi local" not in node | panel, "Se vio el enlace activo con códigos distintos.")
        require("Persiana · sin lecturas" in panel and "50 %" not in panel, "El panel mostró telemetría con un código distinto.")
        for label in ("Abrir", "Cerrar"):
            require(self.panel.button(label).get("enabled") == "false", f"El botón {label} quedó habilitado con código distinto.")
        self.observe("enlace rechazado", {"explicit_code_mismatch_observed": True, "panel_telemetry": False, "manual_controls": False})
        self.panel.top()
        self.screen("codigos-distintos")

    def P6(self) -> None:
        for percent, opened in ((70, False), (46, True)):
            self.baseline()
            if not self.panel.wifi_ip() or self.panel.shell("settings", "get", "global", "wifi_on") not in ("1", "3"):
                raise Unavailable("P6 requiere el panel conectado por Wi-Fi antes de provocar la interrupción.")
            self.set_light(percent)
            self.panel_state(percent, opened)
            self.command("Abrir", "abrir persiana", "Modo · manual", "Persiana · abierta (90°)")
            timers = {device.serial: device.notifications().get(3, {}).get("updated_ms", 0) for device in (self.node, self.panel)}
            self.screen(f"luz-{percent}-manual")
            try:
                self.panel.shell("svc", "wifi", "disable")
                self.node.wait_texts("Modo · automático", "Persiana · " + ("abierta (90°)" if opened else "cerrada (0°)"), timeout=12)
                self.panel.wait_texts("Persiana · sin lecturas", timeout=12)
                for device in (self.node, self.panel):
                    self.notification(device, 3, newer_than=timers[device.serial], title="Enlace cerrado")
                self.observe("retorno a automático tras cortar Wi-Fi", {"light_percent": percent, "open": opened})
                self.screen(f"luz-{percent}-sin-enlace")
            finally:
                self.panel.shell("svc", "wifi", "enable")
                wait_for(self.panel.wifi_ip, 25, "El panel no recuperó IPv4 después de reactivar Wi-Fi.")

    def P7(self) -> None:
        self.panel.request_and_deny_notifications()
        self.panel.wait_texts("Habilita las notificaciones para evidenciar alertas y comandos.")
        self.screen("permiso-denegado", self.panel)
        self.prepare(allow_panel_notifications=False)
        self.connect()
        self.set_light(46)
        self.panel_state(46, True)
        self.command("Cerrar", "cerrar persiana", "Modo · manual", "Persiana · cerrada (0°)")
        require(self.panel.notification_state() is False, "El permiso cambió durante la comprobación.")
        self.observe("conectar, medir y controlar con el permiso denegado", True)
        self.screen("control-sin-permiso")

    def S1(self) -> None:
        self.baseline()
        self.set_light(70)
        self.panel_state(70, False)
        for index, option in enumerate(("Sensor ausente", "Lectura fuera de rango"), 1):
            self.command("Abrir", "abrir persiana", "Modo · manual", "Persiana · abierta (90°)")
            last = self.panel.notifications().get(4, {}).get("updated_ms", 0)
            self.node.sensor(option)
            fault = f"{option} · persiana en posición segura"
            for device in (self.node, self.panel):
                device.wait_texts("Sin lectura", fault, "Persiana · cerrada (0°)", "Modo · seguro")
                require(device.button("Desconectar").get("enabled") == "true", "Sesión cerrada durante fallo del sensor.")
            for label in ("Abrir", "Cerrar"):
                require(self.panel.button(label).get("enabled") == "false", f"{label} activo durante {option.lower()}.")
            self.notification(self.panel, 4, newer_than=last, title="Sensor sin lectura válida")
            self.observe("posición segura con enlace activo y mandos manuales deshabilitados", option)
            self.screen(f"fallo-{index}")
            self.node.sensor("Lectura válida")
            self.panel.top()
            self.panel_state(70, False)
            self.observe("recuperación automática tras lectura válida", option)
            self.screen(f"recuperacion-{index}")
        self.set_light(0)
        self.panel_state(0, True)
        self.observe("0 % como lectura válida", {"automatic": True, "open": True})
        self.screen("cero-valido")


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb", help="ADB binary path or command on PATH")
    parser.add_argument("--node", required=True, help="dedicated emulator serial for the node")
    parser.add_argument("--panel", required=True, help="a distinct dedicated emulator serial for the panel")
    parser.add_argument("--node-ip", help="optional local IPv4 override for emulator networks")
    parser.add_argument("--apk", type=Path, help="APK to install on the two selected emulators; omit to use local installs")
    parser.add_argument("--evidence", type=Path, required=True, help="directory for dated local evidence and JSON report")
    parser.add_argument("--case", choices=CASES, action="append", help="repeatable; default is all eight cases")
    args = parser.parse_args()
    if args.node == args.panel:
        parser.error("--node and --panel must be different emulator serials")
    if args.apk is not None and not args.apk.is_file():
        parser.error("APK path must be an existing file")
    if args.node_ip is not None:
        try:
            address = IPv4Address(args.node_ip)
        except ValueError:
            parser.error("--node-ip must be an IPv4 address")
        if not address.is_private or address.is_loopback or address.is_unspecified:
            parser.error("--node-ip must be a usable private address")
    return args


def main() -> int:
    args = parse_args()
    path = args.evidence / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")
    path.mkdir(parents=True, exist_ok=False)
    chosen = list(dict.fromkeys(args.case or CASES))
    report = {"started_at_utc": timestamp(), "apk_sha256": None, "devices": {}, "results": []}
    if args.apk is not None:
        with args.apk.open("rb") as file:
            report["apk_sha256"] = file_digest(file, "sha256").hexdigest()
    devices = []
    try:
        node, panel = Android(args.adb, args.node), Android(args.adb, args.panel)
        devices = [node, panel]
        for role, device in (("nodo", node), ("panel", panel)):
            device.preflight()
            device.install(args.apk)
            report["devices"][role] = device.info
        node_ip = args.node_ip or node.wifi_ip()
        if node_ip is None or not panel.wifi_ip():
            raise Unavailable("Falta una interfaz Wi-Fi con IPv4 en los emuladores seleccionados.")
        if node_ip == panel.wifi_ip():
            raise Unavailable("Ambos emuladores tienen la misma IPv4. Comprueba la red virtual compartida.")
        tests = Tests(node, panel, node_ip, path)
        for case in chosen:
            tests.case, tests.notes = case, []
            result = {"case": case, "started_at_utc": timestamp()}
            try:
                getattr(tests, case)()
                result["status"] = "PASS"
            except Unavailable as exc:
                result.update(status="NO EJECUTADO", detail=str(exc))
            except AssertionError as exc:
                result.update(status="FAIL", detail=str(exc))
            if result["status"] != "PASS":
                for device in devices:
                    try:
                        tests.screen("estado-incompleto", device)
                    except Unavailable:
                        pass
            result.update(ended_at_utc=timestamp(), observations=tests.notes)
            report["results"].append(result)
            print(f"{case}: {result['status']} {result.get('detail', '')}".strip(), flush=True)
    except Unavailable as exc:
        report["preflight"] = str(exc)
        report["results"].extend({"case": case, "status": "NO EJECUTADO", "detail": str(exc)} for case in chosen)
        print(str(exc), file=sys.stderr)
    finally:
        for device in devices:
            device.cleanup()
        report["ended_at_utc"] = timestamp()
        destination = path / "resultados.json"
        destination.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(destination)
    return 0 if all(result["status"] == "PASS" for result in report["results"]) else 1


if __name__ == "__main__":
    raise SystemExit(main())
