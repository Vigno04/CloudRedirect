#!/usr/bin/env python3
"""
Universal localization sync & validator for CloudRedirect (Windows, Android, Linux).

Source of truth:
  CloudRedirect/i18n/{en,es,it,pt-BR,zh-CN}.json

Targets:
  - Windows: CloudRedirect/ui/Resources/Strings*.resx
  - Android: CloudRedirect/android/app/src/main/res/values*/strings.xml
  - Linux:   ui-linux/CMakeLists.txt embeds CloudRedirect/i18n/*.json directly

Usage:
  python CloudRedirect/scripts/sync_i18n.py          # Validate & generate all targets
  python CloudRedirect/scripts/sync_i18n.py --check  # Validate parity, placeholders & target freshness
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
I18N_DIR = ROOT / "i18n"

LANGUAGES = {
    "en": {
        "resx": ROOT / "ui" / "Resources" / "Strings.resx",
        "android_dir": ROOT / "android" / "app" / "src" / "main" / "res" / "values",
    },
    "es": {
        "resx": ROOT / "ui" / "Resources" / "Strings.es.resx",
        "android_dir": ROOT / "android" / "app" / "src" / "main" / "res" / "values-es",
    },
    "it": {
        "resx": ROOT / "ui" / "Resources" / "Strings.it.resx",
        "android_dir": ROOT / "android" / "app" / "src" / "main" / "res" / "values-it",
    },
    "pt-BR": {
        "resx": ROOT / "ui" / "Resources" / "Strings.pt-BR.resx",
        "android_dir": ROOT / "android" / "app" / "src" / "main" / "res" / "values-pt-rBR",
    },
    "zh-CN": {
        "resx": ROOT / "ui" / "Resources" / "Strings.zh-CN.resx",
        "android_dir": ROOT / "android" / "app" / "src" / "main" / "res" / "values-zh-rCN",
    },
}

LINUX_I18N_DIR = ROOT / "ui-linux" / "i18n"


def to_snake_case(key: str) -> str:
    """Convert PascalCase_With_Underscores to Android snake_case resource name."""
    s = re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", key)
    s = re.sub(r"[^a-zA-Z0-9_]", "_", s)
    s = re.sub(r"_+", "_", s).strip("_").lower()
    return s


def convert_placeholders_to_android(text: str) -> str:
    """Convert {0}, {1}, ... placeholders to Android %1$s, %2$s, ..."""
    return re.sub(r"\{(\d+)\}", lambda m: f"%{int(m.group(1)) + 1}$s", text)


def escape_android_xml(text: str) -> str:
    """Escape text for Android strings.xml (including leading @/? and literal % when formatted)."""
    has_placeholders = bool(re.search(r"\{(\d+)\}", text))
    if has_placeholders:
        # Escape literal '%' before substituting {0} -> %1$s so Android String.format won't choke
        text = text.replace("%", "%%")
    text = convert_placeholders_to_android(text)
    text = text.replace("&", "&amp;")
    text = text.replace("<", "&lt;")
    text = text.replace(">", "&gt;")
    text = text.replace("\\", "\\\\")
    text = text.replace("'", "\\'")
    text = text.replace('"', '\\"')
    text = text.replace("\n", "\\n")
    if text.startswith("@") or text.startswith("?"):
        text = "\\" + text
    return text


def load_catalogs() -> dict[str, dict[str, str]]:
    catalogs: dict[str, dict[str, str]] = {}
    for lang in LANGUAGES:
        path = I18N_DIR / f"{lang}.json"
        if not path.exists():
            raise FileNotFoundError(f"Missing i18n catalog: {path}")
        with path.open("r", encoding="utf-8") as f:
            catalogs[lang] = json.load(f)
    return catalogs


def validate_catalogs(catalogs: dict[str, dict[str, str]]) -> list[str]:
    errors: list[str] = []
    base = catalogs["en"]
    base_keys = set(base.keys())

    for lang, data in catalogs.items():
        if lang == "en":
            continue
        keys = set(data.keys())
        missing = sorted(base_keys - keys)
        extra = sorted(keys - base_keys)
        empty = sorted(k for k in (base_keys & keys) if not str(data[k]).strip() and str(base[k]).strip())
        if missing:
            errors.append(f"[{lang}] Missing {len(missing)} key(s): {', '.join(missing[:10])}")
        if extra:
            errors.append(f"[{lang}] Extra {len(extra)} key(s): {', '.join(extra[:10])}")
        if empty:
            errors.append(f"[{lang}] Empty {len(empty)} key(s): {', '.join(empty[:10])}")

        for k in base_keys & keys:
            p_en = set(re.findall(r"\{(\d+)\}", base[k]))
            p_lang = set(re.findall(r"\{(\d+)\}", data[k]))
            if p_en != p_lang:
                errors.append(f"[{lang}] Placeholder mismatch on '{k}': en={sorted(p_en)} vs {lang}={sorted(p_lang)}")

    # Check Android snake_case collisions for Android_* keys
    android_keys = [k for k in base_keys if k.startswith("Android_")]
    seen: dict[str, str] = {}
    for k in android_keys:
        snake = to_snake_case(k)
        if snake in seen:
            errors.append(f"Android key collision: '{k}' and '{seen[snake]}' -> '{snake}'")
        seen[snake] = k

    return errors


def render_android_strings(lang: str, data: dict[str, str]) -> str:
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        '<!-- AUTO-GENERATED by CloudRedirect/scripts/sync_i18n.py. Do not edit manually. -->',
        '<resources>',
    ]
    if lang == "en":
        lines.append('    <string name="app_name" translatable="false">CloudRedirect</string>')

    android_keys = sorted(k for k in data if k.startswith("Android_"))
    for key in android_keys:
        res_name = to_snake_case(key)
        val = escape_android_xml(data[key])
        lines.append(f'    <string name="{res_name}">{val}</string>')

    lines.append('</resources>')
    return "\n".join(lines) + "\n"


def write_android_strings(catalogs: dict[str, dict[str, str]]) -> None:
    for lang, cfg in LANGUAGES.items():
        out_dir: Path = cfg["android_dir"]
        out_dir.mkdir(parents=True, exist_ok=True)
        out_file = out_dir / "strings.xml"
        out_file.write_text(render_android_strings(lang, catalogs[lang]), encoding="utf-8")


def write_windows_resx(catalogs: dict[str, dict[str, str]]) -> None:
    for lang, cfg in LANGUAGES.items():
        resx_path: Path = cfg["resx"]
        if not resx_path.exists():
            continue
        tree = ET.parse(resx_path)
        root = tree.getroot()
        desired = {k: v for k, v in catalogs[lang].items() if not k.startswith("Android_")}
        existing = {elem.attrib["name"]: elem for elem in root.findall("data")}

        # Prune keys removed from catalog or Android-only
        for key, elem in list(existing.items()):
            if key not in desired:
                root.remove(elem)
                del existing[key]

        for key, val in desired.items():
            if key in existing:
                val_elem = existing[key].find("value")
                if val_elem is None:
                    val_elem = ET.SubElement(existing[key], "value")
                val_elem.text = val
            else:
                data_elem = ET.SubElement(root, "data", {"name": key, "xml:space": "preserve"})
                val_elem = ET.SubElement(data_elem, "value")
                val_elem.text = val

        ET.indent(tree, space="  ")
        tree.write(resx_path, encoding="utf-8", xml_declaration=True)


def check_targets_in_sync(catalogs: dict[str, dict[str, str]]) -> list[str]:
    errors: list[str] = []
    for lang, cfg in LANGUAGES.items():
        # Check Android strings.xml
        android_file = cfg["android_dir"] / "strings.xml"
        expected_xml = render_android_strings(lang, catalogs[lang])
        if not android_file.exists():
            errors.append(f"[{lang}] Missing Android strings file: {android_file}")
        else:
            actual_xml = android_file.read_text(encoding="utf-8")
            if actual_xml != expected_xml:
                errors.append(f"[{lang}] Android strings.xml out of sync: {android_file}")

        # Check Windows .resx key/value parity
        resx_path: Path = cfg["resx"]
        if not resx_path.exists():
            errors.append(f"[{lang}] Missing Windows resx file: {resx_path}")
        else:
            tree = ET.parse(resx_path)
            root = tree.getroot()
            actual_resx = {
                elem.attrib["name"]: (elem.find("value").text or "") if elem.find("value") is not None else ""
                for elem in root.findall("data")
            }
            desired = {k: v for k, v in catalogs[lang].items() if not k.startswith("Android_")}
            missing = sorted(set(desired) - set(actual_resx))
            extra = sorted(set(actual_resx) - set(desired))
            mismatched = sorted(k for k in (set(desired) & set(actual_resx)) if actual_resx[k] != desired[k])
            if missing:
                errors.append(f"[{lang}] {resx_path.name} missing {len(missing)} key(s): {', '.join(missing[:5])}")
            if extra:
                errors.append(f"[{lang}] {resx_path.name} has {len(extra)} extra/stale key(s): {', '.join(extra[:5])}")
            if mismatched:
                errors.append(f"[{lang}] {resx_path.name} has {len(mismatched)} value mismatch(es): {', '.join(mismatched[:5])}")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description="Sync and validate CloudRedirect universal i18n.")
    parser.add_argument("--check", action="store_true", help="Validate parity, placeholders, and generated target sync without writing files.")
    args = parser.parse_args()

    catalogs = load_catalogs()
    errors = validate_catalogs(catalogs)
    if args.check and not errors:
        errors.extend(check_targets_in_sync(catalogs))
    if errors:
        print("i18n validation FAILED:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(f"i18n validation passed: {len(catalogs['en'])} keys across {len(catalogs)} languages.")
    if args.check:
        return 0

    write_android_strings(catalogs)
    write_windows_resx(catalogs)
    print("Synced Android strings.xml and Windows .resx.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
