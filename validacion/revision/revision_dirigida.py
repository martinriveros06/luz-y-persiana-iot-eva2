"""Pruebas dirigidas de la revisión independiente (casos D1–D9).

Complementa adb_validate.py sin modificarlo. Cada caso compara lo observado con el
comportamiento deseado y registra PASS, FAIL o NO EJECUTADO. Un FAIL aquí describe un
hallazgo de la revisión; no cambia el criterio de aceptación de P1–P7 ni de S1.
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
from hashlib import file_digest
import json
from pathlib import Path
import re
from secrets import randbelow
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from adb_validate import APP, Android, Tests, Unavailable, require, timestamp, wait_for  # noqa: E402


CASES = ("D1", "D2", "D3", "D4", "D5", "D6", "D7", "D8", "D9")
PERMISSION_BUTTONS = ("Habilitar notificaciones", "Abrir ajustes de notificaciones")
REJECTED = {
    "Los códigos de vinculación no coinciden.",
    "Conexión interrumpida. Revisa la red local, la dirección del nodo y el código.",
}


class Directed(Tests):
    def back_to_setup(self, *devices: Android) -> None:
        for device in devices or (self.node, self.panel):
            device.top()
            device.click("Volver a conexión")
            device.wait_texts("Conexión")

    def reconnect(self) -> None:
        """Como Tests.connect, sin exigir 50 %: el nodo conserva la luz de la sesión anterior."""
        code = f"{randbelow(1_000_000):06d}"
        self.node.input("6 dígitos iguales en ambas instancias", code)
        self.node.click("Esperar al panel")
        self.node.wait_texts("Nodo listo. Puerto local 5050.")
        self.panel.click("Panel")
        self.panel.input("6 dígitos iguales en ambas instancias", code)
        self.panel.input("Ejemplo: 10.0.2.16", self.node_ip)
        self.panel.click("Conectar al nodo")
        self.node.wait_texts("Conectado por Wi-Fi local", "Nodo IoT")
        self.panel.wait_texts("Conectado por Wi-Fi local", "Panel de control", "Modo · automático")

    def status_line(self, device: Android) -> str:
        """Texto de la línea de estado: el tercer texto de la pantalla, bajo el subtítulo."""
        ordered = [n.get("text", "") for n in device.app_nodes() if n.get("text")]
        marker = "Luz relativa y control de una persiana simulada"
        return ordered[ordered.index(marker) + 1] if marker in ordered else ""

    def flags(self, device: Android) -> str:
        raw = device.shell("dumpsys", "package", APP)
        match = re.search(r"android\.permission\.POST_NOTIFICATIONS: (granted=\w+, flags=\[[^\]]*\])", raw)
        return match[1] if match else "no expuesto"

    # D1 · P6 pide comprobar que la conexión se puede restablecer. El guion histórico
    # reinicia la app entre rondas; aquí se reconecta desde la propia interfaz.
    def D1(self) -> None:
        self.baseline()
        self.set_light(70)
        self.panel_state(70, False)
        self.command("Abrir", "abrir persiana", "Modo · manual", "Persiana · abierta (90°)")
        try:
            self.panel.shell("svc", "wifi", "disable")
            self.node.wait_texts("Modo · automático", "Persiana · cerrada (0°)", timeout=12)
            self.panel.wait_texts("Persiana · sin lecturas", timeout=12)
            self.observe("estado tras el corte", {"nodo": self.status_line(self.node), "panel": self.status_line(self.panel)})
            self.screen("sin-enlace")
        finally:
            self.panel.shell("svc", "wifi", "enable")
            wait_for(self.panel.wifi_ip, 25, "El panel no recuperó IPv4 después de reactivar Wi-Fi.")
        self.back_to_setup()
        self.reconnect()
        self.panel_state(70, False)
        self.command("Abrir", "abrir persiana", "Modo · manual", "Persiana · abierta (90°)")
        self.observe("reconexión desde la interfaz sin reiniciar la app", True)
        self.screen("reconectado")

    # D2 · Cierre ordenado desde el panel con la persiana en manual.
    def D2(self) -> None:
        self.baseline()
        self.set_light(46)
        self.panel_state(46, True)
        self.command("Cerrar", "cerrar persiana", "Modo · manual", "Persiana · cerrada (0°)")
        before = self.node.notifications().get(3, {}).get("updated_ms", 0)
        self.panel.click("Desconectar")
        self.node.wait_texts("Modo · automático", "Persiana · abierta (90°)", timeout=10)
        self.observe("estado del nodo", self.status_line(self.node))
        self.notification(self.node, 3, newer_than=before, title="Enlace cerrado")
        self.screen("panel-desconecto")
        self.back_to_setup(self.node)
        self.reconnect()
        self.panel_state(46, True)
        self.observe("nodo en automático y reconexión tras «Desconectar»", True)

    # D3 · Código distinto y reintento con el código correcto sin reiniciar la app.
    def D3(self) -> None:
        self.prepare()
        self.connect(correct_code=False)
        for device in (self.node, self.panel):
            wait_for(lambda: REJECTED.intersection(device.texts()) or None, 22,
                     f"{device.serial}: no se observó el rechazo de la sesión.")
        self.observe("rechazo", {"nodo": self.status_line(self.node), "panel": self.status_line(self.panel)})
        self.back_to_setup()
        self.connect()
        self.panel_state(50, False)
        self.observe("enlace correcto después de un rechazo, sin reiniciar", True)
        self.screen("reintento-correcto")

    # D4 · Los umbrales límite deben cambiar la regla automática; 9 y 91 no se envían.
    def D4(self) -> None:
        self.baseline()
        self.set_light(70)
        self.panel_state(70, False)
        alert = self.panel.notifications().get(2, {}).get("updated_ms", 0)
        self.threshold(90)
        self.panel_state(70, True)
        self.node.wait_texts("Persiana · abierta (90°)", "Modo · automático", "Umbral · 90 %")
        self.notification(self.panel, 2, newer_than=alert, title="Luz bajo el umbral")
        self.screen("umbral-90")
        self.threshold(10)
        self.panel_state(70, False)
        self.node.wait_texts("Persiana · cerrada (0°)", "Modo · automático", "Umbral · 10 %")
        for invalid in ("9", "91"):
            self.panel.input("10 a 90 %", invalid)
            self.panel.click("Cambiar umbral")
            time.sleep(1.5)
            self.panel.top()
            texts = self.panel.texts()
            require("Umbral · 10 %" in texts, f"El umbral cambió al escribir {invalid}.")
            require(f"Confirmado: umbral al {invalid} %" not in texts, f"Se confirmó el umbral inválido {invalid}.")
            self.observe("umbral inválido no enviado", {"valor": invalid, "estado": self.status_line(self.panel)})
        self.threshold(50)
        self.panel_state(70, False)
        self.observe("los límites 10 y 90 cambian la regla automática", True)

    # D5 · La línea de estado del panel no debe afirmar «Confirmado: abrir persiana»
    # cuando el nodo ya cerró por fallo de sensor.
    def D5(self) -> None:
        self.baseline()
        self.set_light(70)
        self.panel_state(70, False)
        self.command("Abrir", "abrir persiana", "Modo · manual", "Persiana · abierta (90°)")
        self.node.sensor("Sensor ausente")
        self.panel.wait_texts("Sin lectura", "Persiana · cerrada (0°)", "Modo · seguro")
        time.sleep(1.5)
        during = self.status_line(self.panel)
        self.screen("fallo", self.panel)
        self.node.sensor("Lectura válida")
        self.panel.top()
        self.panel_state(70, False)
        time.sleep(1.5)
        after = self.status_line(self.panel)
        self.screen("recuperado", self.panel)
        self.observe("línea de estado del panel", {"durante_el_fallo": during, "tras_recuperar": after})
        require(during != "Confirmado: abrir persiana",
                "El panel sigue mostrando «Confirmado: abrir persiana» con la persiana cerrada en modo seguro.")
        require(after == "Conectado por Wi-Fi local",
                "Tras recuperar la lectura el panel no vuelve a «Conectado por Wi-Fi local».")
        require(after != "Confirmado: abrir persiana",
                "El panel sigue mostrando «Confirmado: abrir persiana» con la persiana cerrada en automático.")

    # D6 · Tras la segunda denegación Android deja de mostrar el diálogo. El botón del
    # permiso debe seguir ofreciendo una salida visible.
    def D6(self) -> None:
        panel = self.panel
        try:
            panel.request_and_deny_notifications()
            self.observe("primera denegación", self.flags(panel))
            panel.top()
            panel.click("Habilitar notificaciones")
            time.sleep(2.0)
            self.screen("segundo-toque", panel)
            self.observe("paquetes tras el segundo toque", sorted({n.get("package", "") for n in panel.hierarchy()}))
            deny = wait_for(
                lambda: next((n for n in panel.hierarchy()
                              if "permission_deny" in n.get("resource-id", "")), None),
                10, "Android no mostró el segundo diálogo de permiso.")
            panel.tap_element(deny)
            panel.wait_texts("Conexión")
            time.sleep(1.0)
            self.observe("segunda denegación", self.flags(panel))
            before = sorted(panel.texts() - {""})
            self.screen("denegado-dos-veces", panel)
            label = next((text for text in PERMISSION_BUTTONS if text in before), None)
            require(label is not None, "No se encontró el botón del permiso tras la segunda denegación.")
            panel.click(label)
            time.sleep(3.0)
            nodes = panel.hierarchy()
            packages = sorted({n.get("package", "") for n in nodes} - {""})
            after = sorted({n.get("text", "") for n in nodes if n.get("package") == APP} - {""})
            left_app = APP not in packages or any("settings" in p or "permissioncontroller" in p for p in packages)
            self.screen("tercer-toque", panel)
            self.observe("tercer toque en el botón del permiso", {
                "boton": label, "paquetes_en_pantalla": packages,
                "texto_cambio": after != before, "abrio_dialogo_o_ajustes": left_app,
            })
            require(left_app or label != "Habilitar notificaciones" or after != before,
                    "El botón «Habilitar notificaciones» no produce ninguna reacción visible tras la segunda denegación.")
        finally:
            panel.shell("am", "force-stop", "com.android.settings", allow_error=True)
            panel.shell("pm", "clear-permission-flags", APP, "android.permission.POST_NOTIFICATIONS",
                        "user-set", "user-fixed", allow_error=True)
            panel.shell("pm", "grant", APP, "android.permission.POST_NOTIFICATIONS", allow_error=True)

    # D7 · Guía §3.7: la sesión no debe perderse al rotar el teléfono.
    def D7(self) -> None:
        self.baseline()
        self.set_light(70)
        self.panel_state(70, False)
        self.command("Abrir", "abrir persiana", "Modo · manual", "Persiana · abierta (90°)")
        panel = self.panel
        auto = panel.shell("settings", "get", "system", "accelerometer_rotation")
        try:
            panel.shell("settings", "put", "system", "accelerometer_rotation", "0")
            panel.shell("settings", "put", "system", "user_rotation", "1")
            time.sleep(4.0)
            panel_texts = panel.texts()
            node_texts = self.node.texts()
            self.screen("panel-rotado")
            alive = "Panel de control" in panel_texts and "Modo · manual" in panel_texts
            self.observe("tras rotar el panel", {
                "panel_conserva_la_sesion": alive,
                "panel_volvio_a_conexion": "Conexión" in panel_texts,
                "panel_estado": self.status_line(panel),
                "nodo_estado": self.status_line(self.node),
                "nodo_modo": sorted(t for t in node_texts if t.startswith(("Modo ·", "Persiana ·"))),
            })
            require(alive, "Al rotar el panel la sesión se cierra y la app vuelve a «Conexión» sin avisar.")
            self.command("Cerrar", "cerrar persiana", "Modo · manual", "Persiana · cerrada (0°)")
        finally:
            panel.shell("settings", "put", "system", "user_rotation", "0")
            time.sleep(1.5)
            panel.shell("settings", "put", "system", "accelerometer_rotation", auto if auto in ("0", "1") else "1")

    # D8 · Guía §3.5: el nodo abre el puerto 5050 «y muestra su IP».
    def D8(self) -> None:
        self.prepare()
        self.node.input("6 dígitos iguales en ambas instancias", "135790")
        self.node.click("Esperar al panel")
        self.node.wait_texts("Nodo listo. Puerto local 5050.")
        time.sleep(0.8)
        texts = self.node.texts()
        self.screen("nodo-esperando", self.node)
        shown = any(self.node_ip in text for text in texts)
        self.observe("pantalla del nodo en espera", {"ip_wlan0": self.node_ip, "ip_visible": shown,
                                                    "estado": self.status_line(self.node)})
        self.node.click("Desconectar")
        require(shown, "El nodo no muestra su IPv4; hay que consultarla por ADB para conectar el panel.")

    # D9 · Nodo a segundo plano con la persiana en manual: debe quedar en automático y
    # el panel debe avisar. Es el comportamiento documentado de las sesiones en primer plano.
    def D9(self) -> None:
        self.baseline()
        self.set_light(70)
        self.panel_state(70, False)
        self.command("Abrir", "abrir persiana", "Modo · manual", "Persiana · abierta (90°)")
        before = self.panel.notifications().get(3, {}).get("updated_ms", 0)
        self.node.shell("input", "keyevent", "3")
        self.panel.wait_texts("Persiana · sin lecturas", timeout=10)
        self.notification(self.panel, 3, newer_than=before, title="Enlace cerrado")
        self.observe("panel", self.status_line(self.panel))
        self.node.shell("am", "start", "-W", "-n", f"{APP}/.MainActivity", timeout=20)
        self.node.wait_texts("Modo · automático", "Persiana · cerrada (0°)", timeout=10)
        self.observe("nodo al volver", self.status_line(self.node))
        self.screen("nodo-volvio")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--node", required=True)
    parser.add_argument("--panel", required=True)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--case", choices=CASES, action="append")
    args = parser.parse_args()
    with args.apk.open("rb") as file:
        sha256 = file_digest(file, "sha256").hexdigest()
    path = args.evidence / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")
    path.mkdir(parents=True, exist_ok=False)
    chosen = list(dict.fromkeys(args.case or CASES))
    report = {"started_at_utc": timestamp(), "apk_sha256": sha256, "devices": {}, "results": []}
    devices = []
    try:
        node, panel = Android(args.adb, args.node), Android(args.adb, args.panel)
        devices = [node, panel]
        for role, device in (("nodo", node), ("panel", panel)):
            device.preflight()
            device.install(args.apk)
            report["devices"][role] = device.info
        node_ip = node.wifi_ip()
        if node_ip is None or not panel.wifi_ip() or node_ip == panel.wifi_ip():
            raise Unavailable("Los emuladores necesitan direcciones Wi-Fi distintas.")
        tests = Directed(node, panel, node_ip, path)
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
                        tests.screen("estado-final", device)
                    except Unavailable:
                        pass
            result.update(ended_at_utc=timestamp(), observations=tests.notes)
            report["results"].append(result)
            print(f"{case}: {result['status']} {result.get('detail', '')}".strip(), flush=True)
    except Unavailable as exc:
        report["preflight"] = str(exc)
        print(str(exc), file=sys.stderr)
    finally:
        for device in devices:
            device.cleanup()
        report["ended_at_utc"] = timestamp()
        destination = path / "resultados.json"
        destination.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(destination)
    return 0 if report["results"] and all(r["status"] == "PASS" for r in report["results"]) else 1


if __name__ == "__main__":
    raise SystemExit(main())
