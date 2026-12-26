#!/usr/bin/env python3
"""
Recopilador automático semanal de Maxi Flaix (Flaix FM Oficial).
- Lee el archivo histórico existente `maxiflaix.json` para no perder semanas anteriores.
- Descarga el feed oficial RSS de Maxi Flaix (Héctor Ortega).
- Agrupa las sesiones por semana/fin de semana (hora local Europe/Madrid,
  tratando 00:00-06:00 como parte de la noche en que empezó la sesión).
- Deduplica por ID y guarda el histórico ordenado del más reciente al más antiguo.
"""
import datetime as dt
import email.utils
import json
import os
import pathlib
import sys
import urllib.request
import xml.etree.ElementTree as ET
from zoneinfo import ZoneInfo

FEED_URL = "https://mdstrm.com/feeds/65afe021932b88086588cb4c/65e3275f7bca2d086a5cccd8?property=itunes"
DEFAULT_COVER = "https://is1-ssl.mzstatic.com/image/thumb/Podcasts221/v4/21/c0/2e/21c02e0d-284a-398a-9f8f-330b73549ed0/mza_4335890106129085698.jpeg/600x600bb.jpg"
ITUNES_NS = "{http://www.itunes.com/dtds/podcast-1.0.dtd}"
TZ_ES = ZoneInfo("Europe/Madrid")

DAYS_ES = ["Lun", "Mar", "Mié", "Jue", "Vie", "Sáb", "Dom"]
MONTHS_ES = ["", "Ene", "Feb", "Mar", "Abr", "May", "Jun", "Jul", "Ago", "Sep", "Oct", "Nov", "Dic"]


def parse_duration(raw: str) -> int:
    raw = (raw or "").strip()
    if ":" in raw:
        parts = [int(p) for p in raw.split(":") if p.isdigit()]
        if len(parts) == 3:
            return parts[0] * 3600 + parts[1] * 60 + parts[2]
        if len(parts) == 2:
            return parts[0] * 60 + parts[1]
    if raw.isdigit():
        return int(raw)
    return 3600


def weekend_info(dt_es: dt.datetime) -> tuple[str, str]:
    """Map an episode's Spain local start time to its ISO week / Fri-Sun weekend label."""
    # Shift back 12h so 00:00..05:59 stays attached to the night it started (Fri/Sat night)
    night_date = (dt_es - dt.timedelta(hours=12)).date()
    iso_year, iso_week, _ = night_date.isocalendar()
    # Friday & Sunday of that ISO week
    monday = dt.date.fromisocalendar(iso_year, iso_week, 1)
    friday = monday + dt.timedelta(days=4)
    sunday = monday + dt.timedelta(days=6)
    if friday.month == sunday.month:
        label = f"Finde {friday.day}–{sunday.day} {MONTHS_ES[sunday.month]} {sunday.year}"
    else:
        label = f"Finde {friday.day} {MONTHS_ES[friday.month]}–{sunday.day} {MONTHS_ES[sunday.month]} {sunday.year}"
    return f"{iso_year}-W{iso_week:02d}", label


def main() -> int:
    # Optional Spain-time guard when run from dual-UTC cron (18:00 & 19:00 UTC Sundays)
    if "--only-if-spain-20h" in sys.argv:
        now_es = dt.datetime.now(TZ_ES)
        if now_es.hour != 20:
            print(f"Hora actual en España: {now_es.strftime('%Y-%m-%d %H:%M %Z')} (no son las 20h). Saliendo sin cambios.")
            return 0

    repo_root = pathlib.Path(__file__).resolve().parent.parent
    out_path = repo_root / "maxiflaix.json"

    existing: dict[str, dict] = {}
    if out_path.exists():
        try:
            old = json.loads(out_path.read_text(encoding="utf-8"))
            for ep in old.get("episodes", []):
                if ep.get("id") and ep.get("streamUrl"):
                    existing[ep["id"]] = ep
        except Exception as e:
            print(f"Aviso leyendo archivo previo: {e}", file=sys.stderr)

    req = urllib.request.Request(FEED_URL, headers={"User-Agent": "MochyStreamUpdater/1.0"})
    xml_bytes = urllib.request.urlopen(req, timeout=25).read()
    root = ET.fromstring(xml_bytes)

    # Pull latest 120 episodes from RSS (~10-14 weeks) and merge into cumulative archive
    new_count = 0
    for it in root.findall(".//item")[:120]:
        enc = it.find("enclosure")
        if enc is None:
            continue
        url = (enc.attrib.get("url") or "").strip()
        if not url.startswith("https://"):
            continue
        ep_id = "mf_" + url.split("/")[-1].split(".")[0]
        title = (it.findtext("title") or "Maxi Flaix").strip()
        pub_raw = (it.findtext("pubDate") or "").strip()

        try:
            dt_es = email.utils.parsedate_to_datetime(pub_raw).astimezone(TZ_ES)
        except Exception:
            dt_es = dt.datetime.now(TZ_ES)

        wk_key, wk_label = weekend_info(dt_es)
        day_label = f"{DAYS_ES[dt_es.weekday()]} {dt_es.strftime('%d/%m/%Y')}"
        hour_label = dt_es.strftime("%H:%M")
        dur = parse_duration(it.findtext(ITUNES_NS + "duration") or "3600")
        img_el = it.find(ITUNES_NS + "image")
        ep_img = img_el.attrib.get("href") if (img_el is not None and img_el.attrib.get("href")) else DEFAULT_COVER

        if ep_id not in existing:
            new_count += 1

        existing[ep_id] = {
            "id": ep_id,
            "title": title,
            "date": dt_es.strftime("%d/%m/%Y"),
            "dayLabel": day_label,
            "hour": hour_label,
            "timestamp": int(dt_es.timestamp()),
            "weekKey": wk_key,
            "weekLabel": wk_label,
            "duration": dur,
            "streamUrl": url,
            "cover": ep_img,
        }

    # Sort newest first and build weekend summary list
    episodes = sorted(existing.values(), key=lambda x: x.get("timestamp", 0), reverse=True)
    # Keep up to 400 archived 1h sessions (~1 year of weekends!)
    episodes = episodes[:400]

    weeks_map: dict[str, dict] = {}
    for ep in episodes:
        wk = ep.get("weekKey") or "unknown"
        if wk not in weeks_map:
            weeks_map[wk] = {"key": wk, "label": ep.get("weekLabel") or wk, "count": 0}
        weeks_map[wk]["count"] += 1

    now_es = dt.datetime.now(TZ_ES)
    payload = {
        "show": "Maxi Flaix amb Héctor Ortega",
        "station": "Flaix FM Oficial",
        "cover": DEFAULT_COVER,
        "schedule": "Automático cada domingo a las 20:00h (España)",
        "updatedAt": now_es.strftime("%d/%m/%Y %H:%M %Z"),
        "count": len(episodes),
        "weeks": list(weeks_map.values()),
        "episodes": episodes,
    }

    out_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"[OK] Maxi Flaix actualizado: {len(episodes)} sesiones en {len(weeks_map)} semanas (nuevas: {new_count}).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
