"""Measure P2 with exact screenshot crops after untimed UI calibration."""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
from hashlib import file_digest
from io import BytesIO
import json
from pathlib import Path
import re
import time

from PIL import Image, ImageChops

from adb_validate import APP, Android, Tests, Unavailable, bounds, require, timestamp


LIMIT_SECONDS = 2.0
PROBE_SECONDS = 6.0
POSITIONS = {46: "Persiana · abierta (90°)", 50: "Persiana · cerrada (0°)"}
EXPECTED_MODE = "Modo · automático"
EXPECTED_THRESHOLD = "Umbral · 50 %"


def labels(percent: int) -> tuple[str, str]:
    return f"{percent} %", POSITIONS[percent]


def capture(device: Android) -> tuple[bytes, Image.Image, float, float]:
    requested = time.monotonic()
    raw = device.execute("exec-out", "screencap", "-p", timeout=7)
    completed = time.monotonic()
    with Image.open(BytesIO(raw)) as decoded:
        if decoded.format != "PNG":
            raise Unavailable(f"{device.serial}: la captura no es PNG.")
        image = decoded.convert("RGB")
    return raw, image, requested, completed


def matching(actual: Image.Image, expected: Image.Image, regions: dict[str, tuple[int, ...]]) -> dict[str, bool]:
    require(actual.size == expected.size, "La resolución del panel cambió durante P2.")
    return {
        name: ImageChops.difference(actual.crop(box), expected.crop(box)).getbbox() is None
        for name, box in regions.items()
    }


def pixel_regions(panel: Android, percent: int) -> dict[str, tuple[int, ...]]:
    nodes = panel.app_nodes()
    texts = {node.get("text", "") for node in nodes}
    require({*labels(percent), EXPECTED_MODE, EXPECTED_THRESHOLD}.issubset(texts),
            f"El panel no está en el estado de referencia de {percent} %.")
    regions = {}
    for name, text in zip(("reading", "position"), labels(percent)):
        matches = [node for node in nodes if node.get("text") == text]
        require(len(matches) == 1, f"El texto de referencia {text!r} no es inequívoco.")
        box = bounds(matches[0])
        require(box[0] < box[2] and box[1] < box[3], f"El texto {text!r} no tiene área visible.")
        regions[name] = box
    return regions


def verify_apk(device: Android, expected: str) -> None:
    # Reuse the helper's installed-package observation without passing an APK to install.
    device.install(None)
    location = device.shell("pm", "path", APP)
    match = re.fullmatch(r"package:(/[A-Za-z0-9_./+=~-]+\.apk)", location)
    if match is None:
        raise Unavailable(f"{device.serial}: no se identificó un único APK instalado.")
    digest = device.shell("sha256sum", match[1]).split(maxsplit=1)
    if not digest or digest[0].lower() != expected:
        raise Unavailable(f"{device.serial}: el APK instalado no coincide con el archivo de referencia.")
    device.info["installed_apk_sha256"] = digest[0].lower()


def build_references(tests: Tests, path: Path, report: dict):
    coordinates = {percent: tests.node.slider_position(percent) for percent in POSITIONS}
    report["slider_coordinates_px"] = coordinates
    references = {}
    for percent in POSITIONS:
        tests.node.tap(*coordinates[percent])
        tests.node.wait_texts(f"{percent} %", "Modo · automático")
        tests.panel_state(percent, percent == 46)
        regions = pixel_regions(tests.panel, percent)
        first, image, _, _ = capture(tests.panel)
        time.sleep(0.25)
        second, duplicate, _, _ = capture(tests.panel)
        require(all(matching(duplicate, image, regions).values()),
                f"Los recortes de {percent} % no permanecieron estables.")
        for box in regions.values():
            require(0 <= box[0] < box[2] <= image.width and 0 <= box[1] < box[3] <= image.height,
                    "Un recorte XML quedó fuera de la captura.")
            require(image.crop(box).getextrema() != ((0, 0), (0, 0), (0, 0)),
                    "Un recorte de referencia quedó completamente negro.")
        name = f"referencia-{percent}-panel.png"
        second_name = f"referencia-{percent}-confirmacion-panel.png"
        (path / name).write_bytes(first)
        (path / second_name).write_bytes(second)
        report["references"][str(percent)] = {
            "texts": labels(percent),
            "regions_px": regions,
            "frame": name,
            "stability_check_frame": second_name,
        }
        references[percent] = (image, regions)
    left, left_regions = references[46]
    right, right_regions = references[50]
    require(left_regions == right_regions, "Los textos cambiaron de posición entre las referencias.")
    require(not any(matching(left, right, right_regions).values()),
            "Cada recorte debe distinguir por píxeles ambos estados de referencia.")
    return coordinates, references


def transition(tests: Tests, path: Path, coordinates, references, start: int, target: int, report: dict):
    source, source_regions = references[start]
    goal, regions = references[target]
    baseline, current, _, _ = capture(tests.panel)
    require(all(matching(current, source, source_regions).values()),
            f"La captura inicial no coincide con la referencia de {start} %.")
    prefix = f"p2-{start}-a-{target}"
    baseline_name = f"{prefix}-antes-panel.png"
    (path / baseline_name).write_bytes(baseline)
    result = {
        "from_percent": start,
        "to_percent": target,
        "target_texts": labels(target),
        "baseline_frame": baseline_name,
        "frames": [],
    }
    report["transitions"].append(result)
    begin = time.monotonic()
    tests.node.tap(*coordinates[target])
    result["tap_completed_ms"] = round((time.monotonic() - begin) * 1000, 1)
    while time.monotonic() - begin < PROBE_SECONDS:
        frame, image, requested, received = capture(tests.panel)
        checks = matching(image, goal, regions)
        elapsed = received - begin
        result["frames"].append({
            "capture_started_ms": round((requested - begin) * 1000, 1),
            "png_received_ms": round(elapsed * 1000, 1),
            "matching_regions": checks,
        })
        if all(checks.values()):
            name = f"{prefix}-primera-coincidencia-panel.png"
            (path / name).write_bytes(frame)
            result.update(
                first_match_frame=name,
                observed_upper_bound_ms=round(elapsed * 1000, 1),
                within_limit=elapsed <= LIMIT_SECONDS,
            )
            return
        time.sleep(0.03)
    result["within_limit"] = False
    tests.panel_state(target, target == 46)
    result["untimed_ui_state_verified"] = True


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--node", required=True)
    parser.add_argument("--panel", required=True)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    args = parser.parse_args()
    if args.node == args.panel or not args.apk.is_file():
        parser.error("Se necesitan dos emuladores distintos y un APK existente.")

    with args.apk.open("rb") as apk:
        sha256 = file_digest(apk, "sha256").hexdigest()
    dated = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")
    path = args.evidence / sha256 / dated
    path.mkdir(parents=True, exist_ok=False)
    report = {
        "case": "P2",
        "started_at_utc": timestamp(),
        "apk_sha256": sha256,
        "limit_ms": int(LIMIT_SECONDS * 1000),
        "method": "Reloj monotónico desde antes del toque ADB hasta recibir el PNG completo en Windows. "
                  "Coincidencia exacta de lectura y posición del panel en dos regiones verificadas por XML.",
        "devices": {},
        "references": {},
        "transitions": [],
    }
    devices = []
    try:
        node, panel = Android(args.adb, args.node), Android(args.adb, args.panel)
        devices = [node, panel]
        for role, device in (("nodo", node), ("panel", panel)):
            device.preflight()
            verify_apk(device, sha256)
            report["devices"][role] = device.info
        node_ip, panel_ip = node.wifi_ip(), panel.wifi_ip()
        if not node_ip or not panel_ip or node_ip == panel_ip:
            raise Unavailable("Los emuladores necesitan direcciones Wi-Fi distintas.")
        tests = Tests(node, panel, node_ip, path)
        tests.baseline()
        coordinates, references = build_references(tests, path, report)
        for start, target in ((50, 46), (46, 50)):
            transition(tests, path, coordinates, references, start, target, report)
        report["status"] = (
            "PASS" if all(case["within_limit"] for case in report["transitions"])
            else "NO CONFIRMADO EN 2 S"
        )
    except (Unavailable, AssertionError, OSError, ValueError) as exc:
        report.update(status="NO CONFIRMADO", detail=str(exc))
    finally:
        for device in devices:
            device.cleanup()
        report["ended_at_utc"] = timestamp()
        destination = path / "resultados.json"
        destination.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(f"P2: {report.get('status', 'NO CONFIRMADO')}. {destination}", flush=True)
    return 0 if report["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
