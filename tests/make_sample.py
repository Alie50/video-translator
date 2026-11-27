#!/usr/bin/env python3
"""Generate tests/sample.mp4: 6s video with a black bar and English text on top."""

from pathlib import Path
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
OUT = HERE / "sample.mp4"
BAR_TEXT = "This offer is available now"


def main() -> int:
    if shutil.which("ffmpeg") is None:
        print("[خطأ] ffmpeg غير مثبت", file=sys.stderr)
        return 2

    font = Path("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf")
    if not font.is_file():
        font = Path("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf")
    if not font.is_file():
        print("[خطأ] خط DejaVuSans غير موجود؛ عدّل مسار الخط في make_sample.py", file=sys.stderr)
        return 2

    vf = (
        "drawbox=x=0:y=0:w=iw:h=90:color=black@1:t=fill,"
        f"drawtext=fontfile={font}:text='{BAR_TEXT}':fontcolor=white:"
        "fontsize=36:x=(w-text_w)/2:y=(90-text_h)/2"
    )
    cmd = [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-f", "lavfi", "-i", "color=c=0x2b3a55:s=1280x720:r=25:d=6",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:d=6",
        "-filter_complex", f"[0:v]{vf}[v]",
        "-map", "[v]", "-map", "1:a",
        "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
        "-c:a", "aac", "-shortest", "-movflags", "+faststart", str(OUT),
    ]
    subprocess.run(cmd, check=True)
    print(f"[✓] {OUT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
