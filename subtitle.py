#!/usr/bin/env python3
"""
subtitle.py — أضف ترجمة عربية مدمجة داخل الفيديو (Bottom-center, أبيض بحد أسود).

المسار:
  فيديو -> استخراج صوت (ffmpeg) -> نسخ (faster-whisper) -> ترجمة (DeepTranslator /
  OpenAI) -> ملف SRT -> حرق الترجمة داخل الصورة (ffmpeg/libass).

النص الموجود أصلاً في شريط أسود أعلى الصورة لا يُلمس ولا يُترجم: لا نقوم بأي
قص أو تغيير حجم أو إضافة أشرطة، فقط نضيف طبقة ترجمة في أسفل الصورة.

مثال:
  python subtitle.py input.mp4 --lang ar
  python subtitle.py input.mp4 --lang ar --model tiny --translator google
  python subtitle.py sample.mp4 --lang ar --srt sample.srt   # اختبار الحرق فقط
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
from pathlib import Path

APP_DIR = Path(__file__).resolve().parent
DEFAULT_FONT = APP_DIR / "assets" / "NotoNaskhArabic-Regular.ttf"

ARABIC_RE = re.compile(r"[\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF\uFB50-\uFDFF\uFE70-\uFEFF]")
LETTER_RE = re.compile(r"[^\W\d_]", re.UNICODE)
TIME_RE = re.compile(
    r"(\d{1,3}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*"
    r"(\d{1,3}):(\d{2}):(\d{2})[,.](\d{1,3})"
)


class SubtitleError(Exception):
    """خطأ قابل للعرض للمستخدم."""


# --------------------------------------------------------------------------- #
# أدوات عامة
# --------------------------------------------------------------------------- #
def log(msg: str) -> None:
    print(f"[subtitle] {msg}", flush=True)


def run(cmd, *, capture=False, check=True):
    try:
        return subprocess.run(
            cmd, check=check,
            stdout=subprocess.PIPE if capture else None,
            stderr=subprocess.PIPE if capture else None,
            text=capture,
        )
    except FileNotFoundError as exc:
        raise SubtitleError(f"الأمر غير موجود: {cmd[0]}") from exc
    except subprocess.CalledProcessError as exc:
        err = (exc.stderr or "").strip() if capture else ""
        raise SubtitleError(
            f"فشل الأمر: {' '.join(map(str, cmd[:4]))}...\n"
            + (err[-800:] if err else f"كود الخروج {exc.returncode}")
        ) from exc


def probe(path: Path) -> dict:
    p = run([
        "ffprobe", "-v", "error", "-show_streams", "-show_format",
        "-of", "json", str(path),
    ], capture=True)
    return json.loads(p.stdout)


def check_ffmpeg() -> None:
    for tool in ("ffmpeg", "ffprobe"):
        if shutil.which(tool) is None:
            raise SubtitleError(
                f"{tool} غير مثبّت. ثبّته مثلاً: apt install ffmpeg  (أو brew install ffmpeg)"
            )


def has_audio(info: dict) -> bool:
    return any(s.get("codec_type") == "audio" for s in info.get("streams", []))


def video_size(info: dict) -> tuple[int, int]:
    for s in info.get("streams", []):
        if s.get("codec_type") == "video":
            return int(s.get("width") or 1280), int(s.get("height") or 720)
    return 1280, 720


def format_time(seconds: float) -> str:
    ms = max(0, int(round(seconds * 1000)))
    h, ms = divmod(ms, 3_600_000)
    m, ms = divmod(ms, 60_000)
    s, ms = divmod(ms, 1000)
    return f"{h:02d}:{m:02d}:{s:02d},{ms:03d}"


def parse_time(h, m, s, ms) -> float:
    return int(h) * 3600 + int(m) * 60 + int(s) + int(ms) / 1000


def is_arabic(text: str) -> bool:
    letters = [ch for ch in text if LETTER_RE.match(ch)]
    if not letters:
        return False
    arabic = sum(1 for ch in letters if ARABIC_RE.match(ch))
    return arabic / len(letters) > 0.3


def ff_escape(value: str) -> str:
    """تهريب مسار/قيمة داخل filtergraph الخاص بـ ffmpeg."""
    return value.replace("\\", "\\\\").replace(":", "\\:").replace("'", "\\'")


def normalize_segments(segments: list[dict]) -> list[dict]:
    out, prev_end = [], 0.0
    for seg in segments:
        text = " ".join((seg.get("text") or "").split())
        if not text:
            continue
        start = max(0.0, float(seg.get("start") or 0))
        end = float(seg.get("end") or (start + 0.8))
        if end <= start:
            end = start + 0.8
        start = max(start, prev_end)
        if end <= start:
            end = start + 0.4
        prev_end = end
        out.append({"start": start, "end": end, "text": text})
    return out


# --------------------------------------------------------------------------- #
# SRT
# --------------------------------------------------------------------------- #
def write_srt(segments: list[dict], path: Path) -> None:
    lines = []
    for i, seg in enumerate(segments, 1):
        lines += [
            str(i),
            f"{format_time(seg['start'])} --> {format_time(seg['end'])}",
            seg["text"].replace("\n", " "),
            "",
        ]
    path.write_text("\n".join(lines), encoding="utf-8")
    log(f"تم حفظ الترجمة: {path} ({len(segments)} جمل)")


def read_srt(path: Path) -> list[dict]:
    text = path.read_text(encoding="utf-8-sig", errors="replace")
    blocks = re.split(r"\n\s*\n", text.strip())
    segments = []
    for block in blocks:
        lines = block.splitlines()
        time_line = next((ln for ln in lines if "-->" in ln), None)
        if not time_line:
            continue
        m = TIME_RE.search(time_line)
        if not m:
            continue
        start = parse_time(*m.group(1, 2, 3, 4))
        end = parse_time(*m.group(5, 6, 7, 8))
        body = lines[lines.index(time_line) + 1:]
        segments.append({"start": start, "end": end, "text": " ".join(body).strip()})
    if not segments:
        raise SubtitleError(f"لم يتم العثور على جمل صالحة في {path}")
    return normalize_segments(segments)


# --------------------------------------------------------------------------- #
# استخراج الصوت والنسخ
# --------------------------------------------------------------------------- #
def extract_audio(video: Path, wav: Path) -> None:
    log("استخراج الصوت (16kHz mono PCM)...")
    run([
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-i", str(video), "-vn", "-ac", "1", "-ar", "16000",
        "-c:a", "pcm_s16le", str(wav),
    ])


def load_wav_array(wav: Path):
    """قراءة PCM عبر wave/numpy بدل PyAV (يتجنّب تعارض إصدارات av)."""
    import wave
    import numpy as np
    with wave.open(str(wav), "rb") as w:
        if w.getframerate() != 16000 or w.getnchannels() != 1:
            raise SubtitleError("ملف الصوت المؤقت ليس 16kHz mono كما هو متوقع.")
        raw = w.readframes(w.getnframes())
    return np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0


def transcribe(wav: Path, model_name: str, device: str, language):
    log(f"النسخ باستخدام Whisper ({model_name}, device={device})...")
    audio = load_wav_array(wav)
    try:
        from faster_whisper import WhisperModel
    except ImportError:
        try:
            import whisper  # type: ignore
        except ImportError as exc:
            raise SubtitleError(
                "مكتبة النسخ غير مثبتة. ثبّت إحداهما:\n"
                "  pip install faster-whisper   (موصى به، أقل استهلاكاً للرام)\n"
                "  pip install openai-whisper"
            ) from exc
        log("faster-whisper غير متوفر؛ استخدام openai-whisper كبديل...")
        model = whisper.load_model(model_name)
        result = model.transcribe(audio, language=language, word_timestamps=True)
        segs = []
        for s in result.get("segments", []):
            words = s.get("words") or []
            segs.append({
                "text": s.get("text", ""),
                "start": words[0]["start"] if words else s["start"],
                "end": words[-1]["end"] if words else s["end"],
            })
        return normalize_segments(segs)

    compute = "int8" if device == "cpu" else "float16"
    model = WhisperModel(model_name, device=device, compute_type=compute)
    segments, _info = model.transcribe(
        audio, language=language, beam_size=5, vad_filter=True,
        word_timestamps=True,
    )
    out = []
    for seg in segments:
        words = list(getattr(seg, "words", None) or [])
        out.append({
            "text": seg.text or "",
            "start": words[0].start if words else seg.start,
            "end": words[-1].end if words else seg.end,
        })
    return normalize_segments(out)


# --------------------------------------------------------------------------- #
# الترجمة
# --------------------------------------------------------------------------- #
def openai_translate(text: str, target: str) -> str:
    key = os.environ.get("OPENAI_API_KEY")
    if not key:
        raise SubtitleError("OPENAI_API_KEY غير مضبوط.")
    body = json.dumps({
        "model": os.environ.get("OPENAI_MODEL", "gpt-4o-mini"),
        "temperature": 0,
        "messages": [
            {"role": "system",
             "content": f"Translate the user's text into {target}. "
                        "Return only the translation, no quotes or explanation."},
            {"role": "user", "content": text},
        ],
    }).encode("utf-8")
    req = urllib.request.Request(
        "https://api.openai.com/v1/chat/completions", data=body,
        headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            data = json.load(resp)
    except urllib.error.HTTPError as exc:
        raise SubtitleError(f"فشل طلب OpenAI ترجمة: HTTP {exc.code}") from exc
    except urllib.error.URLError as exc:
        raise SubtitleError(f"تعذّر الاتصال بـ OpenAI: {exc.reason}") from exc
    return data["choices"][0]["message"]["content"].strip()


MYMEMORY_CODES = {
    "en": "en-GB", "ar": "ar-SA", "fr": "fr-FR", "es": "es-ES",
    "de": "de-DE", "it": "it-IT", "pt": "pt-PT", "ru": "ru-RU",
    "ja": "ja-JP", "zh": "zh-CN", "ko": "ko-KR", "hi": "hi-IN",
    "tr": "tr-TR", "fa": "fa-IR", "ur": "ur-PK",
}


def mymemory_translate(text: str, target: str, source: str) -> str:
    from deep_translator import MyMemoryTranslator
    src = MYMEMORY_CODES.get((source or "en").split("-")[0], "en-GB")
    dst = MYMEMORY_CODES.get(target, "ar-SA")
    pieces = [text[i:i + 450] for i in range(0, len(text), 450)]
    try:
        results = MyMemoryTranslator(source=src, target=dst).translate_batch(pieces)
        return " ".join(results)
    except Exception as exc:
        raise SubtitleError(f"فشل ترجمة MyMemory: {exc}") from exc


def google_translate(text: str, target: str, source: str) -> str:
    try:
        from deep_translator import GoogleTranslator
    except ImportError as exc:
        raise SubtitleError(
            "مترجم Google غير مثبت. ثبّت: pip install deep-translator\n"
            "أو اضبط OPENAI_API_KEY واستخدم --translator openai."
        ) from exc
    pieces = [text[i:i + 450] for i in range(0, len(text), 450)]
    translator = GoogleTranslator(source="auto", target=target)
    for attempt in range(2):
        try:
            # دفعة واحدة لتقليل الطلبات (Google يسمح بـ 5 طلبات/ثانية فقط)
            results = translator.translate_batch(pieces)
            return " ".join(results)
        except Exception as exc:  # deep-translator يرفع أنواعاً متعددة
            if "too many" in str(exc).lower() and attempt == 0:
                import time
                time.sleep(2)
                continue
            log("Google محدود/IP محجوب؛ التحويل إلى MyMemory...")
            return mymemory_translate(text, target, source)
    return mymemory_translate(text, target, source)


def translate_segments(segments: list[dict], target: str, provider: str,
                       source: str | None = None) -> list[dict]:
    if target == "ar":
        log("الترجمة إلى العربية (الجمل العربية تُترك كما هي)...")
    else:
        log(f"الترجمة إلى {target}...")
    total, skipped = len(segments), 0
    for seg in segments:
        src = seg["text"]
        already = is_arabic(src) if target == "ar" else bool(re.search(r"[A-Za-z]", src)) and not ARABIC_RE.search(src)
        if already:
            skipped += 1
            continue
        if provider == "openai" or (provider == "auto" and os.environ.get("OPENAI_API_KEY")):
            seg["text"] = openai_translate(src, target)
        elif provider == "none":
            raise SubtitleError(
                "--translator none يعني بلا ترجمة، ولكن توجد جمل غير مترجمة. "
                "استخدم google أو openai."
            )
        else:
            seg["text"] = google_translate(src, target, source or "en")
    log(f"تمت الترجمة: {total - skipped} جملة، تُركت {skipped} جملة بلغتها الأصلية")
    return segments


# --------------------------------------------------------------------------- #
# حرق الترجمة داخل الصورة
# --------------------------------------------------------------------------- #
def shape_for_libass(text: str) -> str:
    """تشكيل احتياطي بـ arabic-reshaper + python-bidi (اختياري --shape)."""
    try:
        import arabic_reshaper
        from bidi.algorithm import get_display
    except ImportError as exc:
        raise SubtitleError(
            "--shape يحتاج: pip install arabic-reshaper python-bidi"
        ) from exc
    return get_display(arabic_reshaper.reshape(text))


def burn(video: Path, srt: Path, out: Path, font: Path,
         font_size: int | None, margin_v: int | None, shape: bool) -> None:
    width, height = video_size(probe(video))
    # استخدم الضلع الأصغر حتى لا يكبر النص في الفيديوهات العمودية
    base = min(width, height)
    font_size = font_size or max(18, base // 18)
    margin_v = margin_v if margin_v is not None else max(12, base // 24)

    work = Path(tempfile.mkdtemp(prefix="subtitle_burn_"))
    try:
        burn_srt = work / "subs.srt"
        if shape:
            shaped = [{**s, "text": shape_for_libass(s["text"])} for s in read_srt(srt)]
            write_srt(shaped, burn_srt)
        else:
            shutil.copyfile(srt, burn_srt)

        fontsdir = font.parent if font.is_file() else APP_DIR / "assets"
        style = (
            f"FontName=Noto Naskh Arabic,FontSize={font_size},"
            f"PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000,"
            f"BackColour=&H80000000,BorderStyle=1,Outline=1,Shadow=0,"
            f"Alignment=2,MarginV={margin_v}"
        )
        vf = (
            f"subtitles=filename={ff_escape(str(burn_srt))}"
            f":fontsdir={ff_escape(str(fontsdir))}"
            f":force_style='{style}'"
        )
        log("حرق الترجمة داخل الصورة (أسفل الوسط، بلا أشرطة إضافية)...")
        run([
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-i", str(video), "-vf", vf,
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
            "-pix_fmt", "yuv420p", "-c:a", "copy",
            "-movflags", "+faststart", str(out),
        ])
    finally:
        shutil.rmtree(work, ignore_errors=True)


# --------------------------------------------------------------------------- #
# CLI
# --------------------------------------------------------------------------- #
def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="أضف ترجمة عربية محروقة داخل الفيديو مع ملف SRT مستقل"
    )
    p.add_argument("input", type=Path, help="مسار الفيديو (mp4)")
    p.add_argument("--lang", default="ar", help="لغة الترجمة الهدف (افتراضي: ar)")
    p.add_argument("--out", type=Path, help="مسار الفيديو الناتج (افتراضي: <name>_<lang>.mp4)")
    p.add_argument("--srt", type=Path, help="استخدم SRT جاهزاً بدل النسخ والترجمة (للاختبار)")
    p.add_argument("--model", default="small", help="حجم نموذج Whisper: tiny|base|small|medium|large-v3")
    p.add_argument("--device", default="cpu", help="cpu أو cuda")
    p.add_argument("--source-lang", default=None, help="لغة الكلام إن كانت معروفة (مثلاً en)")
    p.add_argument("--translator", default="auto", choices=["auto", "google", "openai", "none"])
    p.add_argument("--font", type=Path, default=DEFAULT_FONT, help="ملف الخط العربي")
    p.add_argument("--font-size", type=int, default=None, help="حجم الخط (افتراضي: تلقائي حسب الارتفاع)")
    p.add_argument("--margin-v", type=int, default=None, help="الهامش السفلي بالبكسل")
    p.add_argument("--shape", action="store_true", help="تشكيل نص العرض بـ arabic-reshaper + bidi قبل الحرق")
    p.add_argument("--keep-wav", action="store_true", help="الاحتفاظ بملف الصوت المؤقت")
    return p


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    try:
        check_ffmpeg()
        video = args.input
        if not video.is_file():
            raise SubtitleError(f"الملف غير موجود: {video}")

        out = args.out or video.with_name(f"{video.stem}_{args.lang}.mp4")
        out.parent.mkdir(parents=True, exist_ok=True)
        srt_out = out.with_suffix(".srt")

        info = probe(video)
        if args.srt:
            if not args.srt.is_file():
                raise SubtitleError(f"ملف SRT غير موجود: {args.srt}")
            segments = read_srt(args.srt)
            shutil.copyfile(args.srt, srt_out)
            log(f"تم استخدام SRT جاهز: {args.srt}")
        else:
            if not has_audio(info):
                raise SubtitleError(
                    "لا يوجد مسار صوت في الفيديو. استخدم --srt مع ملف ترجمة جاهز، "
                    "أو زوّد الفيديو بصوت."
                )
            wav = out.with_suffix(".wav")
            extract_audio(video, wav)
            try:
                try:
                    segments = transcribe(wav, args.model, args.device, args.source_lang)
                except SubtitleError:
                    raise
                except Exception as exc:
                    raise SubtitleError(f"فشل النسخ: {exc}") from exc
                if not segments:
                    raise SubtitleError("لم يتم التعرف على أي كلام في الصوت.")
                segments = translate_segments(
                    segments, args.lang, args.translator, args.source_lang
                )
                write_srt(segments, srt_out)
            finally:
                if not args.keep_wav:
                    wav.unlink(missing_ok=True)

        burn(video, srt_out, out, args.font, args.font_size, args.margin_v, args.shape)
        log(f"تم: {out}  |  {srt_out}")
        return 0
    except SubtitleError as exc:
        print(f"[خطأ] {exc}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        print("\n[خطأ] أُلغي التنفيذ.", file=sys.stderr)
        return 130


if __name__ == "__main__":
    sys.exit(main())
