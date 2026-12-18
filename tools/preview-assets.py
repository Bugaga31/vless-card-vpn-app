"""Reuse only the unmodified Tor libraries and GeoIP files from the verified 2.0.2 APK.

The build still compiles HEV, ByeDPI and tpws from source, and downloads the pinned Xray AAR.
This path is isolated to Preview. Stable builds retain their original upstream pins.
"""
import hashlib
from pathlib import Path
import sys
import zipfile


def extract(apk: Path):
    with apk.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    if digest != "b0833177d64d1713eee5d6f770de2e24640424de88c137b6bd76a6c8f13bcf78":
        raise ValueError("Unexpected baseline APK")
    root = Path("app/build/generated")
    pins = Path("app/build.gradle.kts").read_text()
    with zipfile.ZipFile(apk) as archive:
        for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
            directory = root / "tor" / abi
            directory.mkdir(exist_ok=True, parents=True)
            libraries = ["libTor.so", "libLyrebird.so"]
            if abi != "x86_64":
                libraries.append("libConjure.so")
            for lib in libraries:
                data = archive.read(f"lib/{abi}/{lib}")
                if not data.startswith(b"\x7fELF"):
                    raise ValueError(f"Bad library {abi}/{lib}")
                (directory / lib).write_bytes(data)
        geo = root / "tor-geo-assets"
        geo.mkdir(exist_ok=True, parents=True)
        for name in ("geoip", "geoip6"):
            data = archive.read("assets/" + name)
            if hashlib.sha256(data).hexdigest() not in pins:
                raise ValueError(f"Unexpected {name} database")
            (geo / name).write_bytes(data)


if __name__ == "__main__":
    extract(Path(sys.argv[1]))
