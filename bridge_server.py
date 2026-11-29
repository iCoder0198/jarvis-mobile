"""
JARVIS Mobile Bridge Server (Port 8765)

Serves:
  1. The installable JARVIS Mobile PWA (`/` -> `pwa/index.html`)
  2. Token-protected PC Remote Control API (`/api/op`, `/api/metrics`, `/api/notes`)
  3. Native Uzbek Neural TTS (`/api/tts` using uz-UZ-SardorNeural)
  4. Optional Gemini AI proxy (`/api/ai`) so the phone works even without entering a key
"""
from __future__ import annotations

import base64
import hmac
import json
import os
import secrets
import socket
import sys
from pathlib import Path

from fastapi import FastAPI, Header, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse, Response
from pydantic import BaseModel

MOBILE_DIR = Path(__file__).resolve().parent
PWA_DIR = MOBILE_DIR / "pwa"
CFG_FILE = MOBILE_DIR / "bridge_config.json"
JARVIS_DIR = MOBILE_DIR.parent / "JARVIS"

if str(JARVIS_DIR) not in sys.path:
    sys.path.insert(0, str(JARVIS_DIR))


def _load_or_create_config() -> dict:
    if CFG_FILE.exists():
        try:
            data = json.loads(CFG_FILE.read_text(encoding="utf-8"))
            if isinstance(data, dict) and data.get("token"):
                return data
        except Exception:
            pass
    data = {
        "token": secrets.token_urlsafe(18),
        "port": 8765,
    }
    CFG_FILE.write_text(json.dumps(data, indent=2), encoding="utf-8")
    return data


BRIDGE_CFG = _load_or_create_config()
TOKEN = str(BRIDGE_CFG["token"])
PORT = int(BRIDGE_CFG.get("port", 8765))


def get_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(1.5)
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"


def _verify_token(x_jarvis_token: str | None) -> None:
    if not x_jarvis_token or not hmac.compare_digest(
        str(x_jarvis_token).encode("utf-8"), TOKEN.encode("utf-8")
    ):
        raise HTTPException(status_code=401, detail="Invalid JARVIS Mobile token")


app = FastAPI(title="JARVIS Mobile Bridge", docs_url=None, redoc_url=None)
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


class OpRequest(BaseModel):
    action: str
    arg: str = ""


class AiRequest(BaseModel):
    text: str
    image_b64: str = ""
    image_mime: str = ""


class TtsRequest(BaseModel):
    text: str


class HoloCardRequest(BaseModel):
    title: str
    text: str
    push_pc: bool = True


class HoloDeleteRequest(BaseModel):
    title: str


class IpCamAddRequest(BaseModel):
    name: str
    url: str


class IpCamNameRequest(BaseModel):
    name: str = ""
    question: str = ""


class IpCamGuardRequest(BaseModel):
    enabled: bool
    name: str = ""


@app.get("/api/ipcam/list")
def api_ipcam_list(x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from core import ip_camera as ipc

    return {
        "ok": True,
        "cameras": ipc.list_cameras(masked=True),
        "guard": ipc.guard_status(),
    }


@app.post("/api/ipcam/add")
def api_ipcam_add(req: IpCamAddRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from core import ip_camera as ipc

    try:
        entry = ipc.add_camera(req.name, req.url)
        return {"ok": True, "camera": entry, "cameras": ipc.list_cameras(masked=True)}
    except Exception as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from None


@app.post("/api/ipcam/delete")
def api_ipcam_delete(req: IpCamNameRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from core import ip_camera as ipc

    ok = ipc.remove_camera(req.name)
    return {"ok": ok, "cameras": ipc.list_cameras(masked=True)}


@app.get("/api/ipcam/scan")
def api_ipcam_scan(x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from core import ip_camera as ipc

    return {"ok": True, "found": ipc.scan_lan_cameras()}


@app.post("/api/ipcam/snap")
def api_ipcam_snap(req: IpCamNameRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from core import ip_camera as ipc

    try:
        jpg, cname, cap = ipc.capture_snapshot(req.name)
        return {
            "ok": True,
            "name": cname,
            "caption": cap,
            "mime": "image/jpeg",
            "image_b64": base64.b64encode(jpg).decode("ascii"),
        }
    except Exception as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from None


@app.post("/api/ipcam/analyze")
def api_ipcam_analyze(req: IpCamNameRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from core import ip_camera as ipc

    try:
        jpg, cname, ans = ipc.analyze_camera(req.name, question=req.question)
        return {
            "ok": True,
            "name": cname,
            "text": ans,
            "mime": "image/jpeg",
            "image_b64": base64.b64encode(jpg).decode("ascii"),
        }
    except Exception as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from None


@app.post("/api/ipcam/guard")
def api_ipcam_guard(req: IpCamGuardRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from core import ip_camera as ipc

    try:
        st = ipc.set_guard(req.enabled, req.name)
        return {"ok": True, "guard": st}
    except Exception as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from None


_HOLO_WEATHER_CACHE: dict = {"at": 0.0, "text": "", "city": ""}


def _holo_dir() -> Path:
    d = JARVIS_DIR / "holo_desk"
    d.mkdir(parents=True, exist_ok=True)
    return d


def _read_holo_layout() -> dict:
    lf = _holo_dir() / "layout.json"
    if lf.is_file():
        try:
            data = json.loads(lf.read_text(encoding="utf-8"))
            if isinstance(data, dict) and isinstance(data.get("panels"), list):
                return data
        except Exception:
            pass
    return {"panels": []}


def _write_holo_layout(data: dict) -> None:
    lf = _holo_dir() / "layout.json"
    lf.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def _queue_holo_pc_cmd(params: dict) -> None:
    cf = _holo_dir() / "remote_cmd.json"
    payload = {"params": params, "ts": __import__("time").time()}
    cf.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")


def _cached_holo_weather(city: str) -> str:
    import time as _t

    now = _t.time()
    if (
        _HOLO_WEATHER_CACHE["text"]
        and _HOLO_WEATHER_CACHE["city"] == city
        and now - _HOLO_WEATHER_CACHE["at"] < 900
    ):
        return _HOLO_WEATHER_CACHE["text"]
    try:
        import requests as _req

        r = _req.get(
            f"https://wttr.in/{city}?format=%c+%t+%w+%h",
            headers={"User-Agent": "curl/8.0"},
            timeout=3.5,
        )
        if r.ok and r.text.strip() and "Unknown" not in r.text:
            txt = " ".join(r.text.strip().split())
            _HOLO_WEATHER_CACHE.update({"at": now, "text": txt, "city": city})
            return txt
    except Exception:
        pass
    return _HOLO_WEATHER_CACHE["text"] or "Maʼlumot yangilanmoqda…"


@app.get("/api/holo")
def api_holo(x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    import time as _t
    import psutil

    layout = _read_holo_layout()
    panels = layout.get("panels") or []

    city = "Urgench"
    for p in panels:
        if p.get("kind") == "weather" and (p.get("options") or {}).get("city"):
            city = str(p["options"]["city"]).strip()
            break

    batt = psutil.sensors_battery()
    vm = psutil.virtual_memory()
    try:
        disk = psutil.disk_usage(os.path.splitdrive(str(JARVIS_DIR))[0] + "\\")
        disk_pct = round(disk.percent)
    except Exception:
        disk_pct = None
    uptime_s = max(0, int(_t.time() - psutil.boot_time()))
    up_h, up_rem = divmod(uptime_s, 3600)
    up_m = up_rem // 60

    notes = []
    try:
        from memory.config_manager import get_plugin_config
        from plugins import _telegram_ops as ops

        cfg = get_plugin_config("telegram_remote")
        raw_notes = ops._load_json(ops._notes_file(cfg), [])
        if isinstance(raw_notes, list):
            notes = raw_notes[:8]
    except Exception:
        pass

    return {
        "ok": True,
        "host": socket.gethostname(),
        "lan_ip": get_lan_ip(),
        "city": city,
        "weather": _cached_holo_weather(city),
        "metrics": {
            "cpu": round(psutil.cpu_percent(interval=0.05)),
            "ram": round(vm.percent),
            "ram_used_gb": round(vm.used / (1024**3), 1),
            "ram_total_gb": round(vm.total / (1024**3), 1),
            "disk": disk_pct,
            "battery": round(batt.percent) if batt is not None else None,
            "plugged": bool(batt.power_plugged) if batt is not None else None,
            "uptime": f"{up_h}s {up_m}d",
        },
        "panels": panels,
        "notes": notes,
    }


@app.post("/api/holo/card")
def api_holo_card(req: HoloCardRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    title = req.title.strip()[:80] or "Holo Karta"
    text = req.text.strip()[:2500]
    if not text:
        raise HTTPException(status_code=400, detail="Karta matni boʻsh boʻlmasligi kerak")

    layout = _read_holo_layout()
    panels = list(layout.get("panels") or [])
    panels.append(
        {
            "kind": "text",
            "x": 0.5,
            "y": 0.5,
            "scale": 1.0,
            "options": {"title": title, "text": text},
        }
    )
    layout["panels"] = panels
    _write_holo_layout(layout)
    if req.push_pc:
        try:
            _queue_holo_pc_cmd({"action": "show", "panel": "text", "title": title, "text": text})
        except Exception:
            pass
    return {"ok": True, "count": len(panels)}


@app.post("/api/holo/delete")
def api_holo_delete(req: HoloDeleteRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    target = req.title.strip()
    layout = _read_holo_layout()
    panels = list(layout.get("panels") or [])
    new_panels = []
    removed = False
    for p in panels:
        if not removed and p.get("kind") == "text" and str((p.get("options") or {}).get("title") or "").strip() == target:
            removed = True
            continue
        new_panels.append(p)
    layout["panels"] = new_panels
    _write_holo_layout(layout)
    return {"ok": True, "removed": removed, "count": len(new_panels)}


@app.get("/api/health")
def api_health(x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    return {"ok": True, "host": socket.gethostname(), "lan_ip": get_lan_ip()}


@app.get("/api/metrics")
def api_metrics(x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    import psutil

    batt = psutil.sensors_battery()
    return {
        "cpu": round(psutil.cpu_percent(interval=0.1)),
        "ram": round(psutil.virtual_memory().percent),
        "battery": round(batt.percent) if batt is not None else None,
        "plugged": bool(batt.power_plugged) if batt is not None else None,
    }


@app.get("/api/notes")
def api_notes(x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from memory.config_manager import get_plugin_config
    from plugins import _telegram_ops as ops

    cfg = get_plugin_config("telegram_remote")
    notes = ops._load_json(ops._notes_file(cfg), [])
    return {"notes": notes if isinstance(notes, list) else []}


@app.post("/api/op")
def api_op(req: OpRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from memory.config_manager import get_plugin_config
    from plugins import _telegram_ops as ops

    cfg = get_plugin_config("telegram_remote")
    try:
        job = ops.produce(req.action, req.arg, cfg)
    except Exception as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from None

    out: dict = {"ok": True, "kind": job.get("kind", "text")}
    if job.get("kind") == "multi":
        texts = []
        for sub in job.get("jobs") or []:
            if sub.get("kind") == "text":
                texts.append(sub.get("text", ""))
            elif sub.get("kind") in ("voice", "audio") and sub.get("data"):
                out["audio_b64"] = base64.b64encode(sub["data"]).decode("ascii")
                out["audio_mime"] = sub.get("mime", "audio/ogg")
            elif sub.get("kind") == "photo" and sub.get("data"):
                out["image_b64"] = base64.b64encode(sub["data"]).decode("ascii")
                out["mime"] = sub.get("mime", "image/jpeg")
        out["text"] = "\n\n".join(t for t in texts if t)
    elif job.get("kind") == "photo":
        out["caption"] = job.get("caption", "")
        out["image_b64"] = base64.b64encode(job.get("data") or b"").decode("ascii")
        out["mime"] = job.get("mime", "image/jpeg")
    elif job.get("kind") in ("voice", "audio"):
        out["audio_b64"] = base64.b64encode(job.get("data") or b"").decode("ascii")
        out["audio_mime"] = job.get("mime", "audio/ogg")
        out["text"] = job.get("caption", "🔊 Audio tayyor.")
    else:
        out["text"] = job.get("text") or job.get("caption") or "Bajarildi."
    return out


@app.post("/api/tts")
def api_tts(req: TtsRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from memory.config_manager import get_plugin_config
    from plugins import _telegram_ops as ops

    cfg = get_plugin_config("telegram_remote")
    voice = str(cfg.get("voice_name") or "uz-UZ-SardorNeural").strip()
    try:
        mp3 = ops._edge_tts_mp3(req.text.strip()[:700], voice=voice)
        return Response(content=mp3, media_type="audio/mpeg")
    except Exception as exc:
        raise HTTPException(status_code=500, detail=str(exc)) from None


@app.post("/api/ai")
def api_ai(req: AiRequest, x_jarvis_token: str | None = Header(default=None)):
    _verify_token(x_jarvis_token)
    from google.genai import types as gtypes
    from core import gemini

    parts: list = [
        "Sen J.A.R.V.I.S san — Dilshod akaning shaxsiy mobil AI yordamchisi. "
        "Oʻzbek tilida aniq, qisqa va foydali javob ber.\n\nSavol: "
        + req.text.strip()
    ]
    if req.image_b64:
        try:
            raw = base64.b64decode(req.image_b64)
            parts.append(
                gtypes.Part.from_bytes(
                    data=raw, mime_type=req.image_mime or "image/jpeg"
                )
            )
        except Exception:
            pass
    reply = gemini.text(parts, timeout_ms=40_000, default="").strip()
    return {"reply": reply or "Hozircha javob olinmadi."}


@app.get("/")
@app.get("/index.html")
def serve_index():
    return FileResponse(PWA_DIR / "index.html")


@app.get("/{filename}")
def serve_static(filename: str):
    if "/" in filename or "\\" in filename or ".." in filename:
        raise HTTPException(status_code=404)
    target = PWA_DIR / filename
    if target.is_file():
        return FileResponse(target)
    raise HTTPException(status_code=404)


if __name__ == "__main__":
    import uvicorn

    ip = get_lan_ip()
    if sys.stdout is not None:
        print(f"[JARVIS-Mobile] Local Wi-Fi URL: http://{ip}:{PORT}/?pc=http://{ip}:{PORT}&token={TOKEN}")
    uvicorn.run(
        app,
        host="0.0.0.0",
        port=PORT,
        log_level="warning",
        log_config=None,
    )
