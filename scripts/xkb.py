"""Stage the three XKB libraries absent from the CordiHost desktop, in Debian 12."""
import json
from pathlib import Path
import shutil
import subprocess
import sysconfig

LIBRARIES = {
    "libxkbcommon0": "libxkbcommon.so.0",
    "libxkbcommon-x11-0": "libxkbcommon-x11.so.0",
    "libxcb-xkb1": "libxcb-xkb.so.1",
}
STAGE = Path(__file__).resolve().parents[1] / "target/xkb"


def main():
    base = Path("/usr/lib") / sysconfig.get_config_var("MULTIARCH")
    STAGE.mkdir(parents=True, exist_ok=True)
    notices = []
    for package, soname in LIBRARIES.items():
        version = subprocess.check_output(
            ["dpkg-query", "-W", "-f=${Version}", package], text=True)
        source = f"https://packages.debian.org/bookworm/{package}"
        print(package, version, soname)
        license_file = f"{package}.txt"
        shutil.copyfile(base / soname, STAGE / soname)
        shutil.copyfile(Path("/usr/share/doc") / package / "copyright", STAGE / license_file)
        notices.append({"name": package, "version": version, "source": source,
                        "license": "See debian/" + license_file})
    (STAGE / "dependencies.json").write_text(json.dumps(notices, indent=2) + "\n")


if __name__ == "__main__":
    main()
