"""Generate synthetic iOS playback fixtures without reading any cloud media."""

import argparse
from pathlib import Path
import subprocess


def run(ffmpeg, directory, *args):
    subprocess.run(
        [ffmpeg, "-hide_banner", "-nostdin", "-loglevel", "error", "-n", *args],
        cwd=directory,
        check=True,
    )


def generate(ffmpeg, directory, seconds, include_large):
    base = (
        "-f", "lavfi", "-i", f"testsrc2=size=480x270:rate=15:duration={seconds}",
        "-f", "lavfi", "-i", f"sine=frequency=440:sample_rate=48000:duration={seconds}",
    )
    run(ffmpeg, directory, *base, "-c:v", "libx264", "-preset", "ultrafast",
        "-g", "30", "-c:a", "aac", "-movflags", "+faststart", "h264-aac.mp4")
    run(ffmpeg, directory, *base, "-c:v", "libx265", "-preset", "ultrafast",
        "-x265-params", "log-level=error:pools=2:frame-threads=1", "-pix_fmt", "yuv420p10le",
        "-tag:v", "hvc1", "-g", "30", "-c:a", "aac", "-movflags", "+faststart", "hevc-main10.mp4")
    (directory / "cue.srt").write_text(
        "1\n00:00:01,000 --> 00:00:03,000\nPiko subtitle fixture\n", encoding="utf-8",
    )
    for source, output, codec in (
        ("h264-aac.mp4", "h264-two-audio.mkv", "aac"),
        ("hevc-main10.mp4", "hevc-dts-ass.mkv", "dca"),
    ):
        run(ffmpeg, directory, "-i", source, "-f", "lavfi", "-i",
            f"sine=frequency=880:sample_rate=48000:duration={seconds}", "-i", "cue.srt",
            "-map", "0:v:0", "-map", "0:a:0", "-map", "1:a:0", "-map", "2:s:0",
            "-c:v", "copy", "-c:a:0", "copy", "-c:a:1", codec, "-ac:a:1", "2",
            "-strict", "-2", "-c:s", "ass", "-metadata:s:a:0", "language=eng",
            "-metadata:s:a:1", "language=jpn", output)
    run(ffmpeg, directory, *base, "-c:v", "libvpx-vp9", "-deadline", "realtime",
        "-cpu-used", "8", "-c:a", "libopus", "vp9-opus.webm")
    run(ffmpeg, directory, *base, "-c:v", "libaom-av1", "-cpu-used", "8",
        "-threads", "2", "-crf", "35", "-c:a", "libopus", "av1-opus.webm")
    for mode, output in (("0", "h264-aac.ts"), ("1", "h264-aac.m2ts")):
        run(ffmpeg, directory, "-i", "h264-aac.mp4", "-c", "copy",
            "-mpegts_m2ts_mode", mode, "-f", "mpegts", output)
    run(ffmpeg, directory, "-i", "h264-aac.mp4", "-map", "0:a", "-c", "copy", "audio-only.m4a")
    with (directory / "h264-aac.mp4").open("rb") as source:
        (directory / "truncated.mp4").write_bytes(source.read(28))
    if include_large:
        run(ffmpeg, directory, "-f", "lavfi", "-i", "testsrc2=size=8192x4096:rate=12:duration=3",
            "-c:v", "libx265", "-preset", "ultrafast", "-x265-params",
            "log-level=error:pools=2:frame-threads=1", "-pix_fmt", "yuv420p10le",
            "-tag:v", "hvc1", "-an", "hevc-8192x4096.mp4")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="new directory for the generated fixtures")
    parser.add_argument("--ffmpeg", default="ffmpeg", help="FFmpeg executable")
    parser.add_argument("--seconds", type=int, default=65, help="use a smaller value for generation smoke checks")
    parser.add_argument("--include-large", action="store_true", help="include a short 8192×4096 decoder stress fixture")
    args = parser.parse_args()
    if args.seconds < 4:
        parser.error("--seconds must allow the subtitle cue to finish")
    args.output.mkdir(parents=True, exist_ok=False)
    generate(args.ffmpeg, args.output, args.seconds, args.include_large)


if __name__ == "__main__":
    main()
