"""Package the current build without installing it into user applications."""
import hashlib
from pathlib import Path
import shutil
import zipfile

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "dist"
VERSION = "0.1.0"


def main():
    OUTPUT.mkdir(exist_ok=True)
    jar = ROOT / "mc-mod" / "build" / "libs" / f"su2mc-{VERSION}.jar"
    if not jar.exists():
        raise SystemExit("Run mc-mod/gradlew.bat build first")
    shutil.copy2(jar, OUTPUT / jar.name)
    plugin = ROOT / "su-plugin"
    with zipfile.ZipFile(OUTPUT / f"su2mc-{VERSION}.rbz", "w", zipfile.ZIP_DEFLATED) as archive:
        for file in sorted(plugin.rglob("*")):
            if file.is_file():
                archive.write(file, file.relative_to(plugin).as_posix())
    with zipfile.ZipFile(OUTPUT / f"su2mc-core-{VERSION}.zip", "w", zipfile.ZIP_DEFLATED) as archive:
        for file in sorted((ROOT / "core-server" / "src").rglob("*.py")):
            archive.write(file, file.relative_to(ROOT).as_posix())
        archive.write(ROOT / "start-core.cmd", "start-core.cmd")
        archive.write(ROOT / "docs" / "quickstart.md", "README.md")
    shutil.copy2(ROOT / "docs" / "quickstart.md", OUTPUT / "README.md")
    names = [f"su2mc-{VERSION}.jar", f"su2mc-{VERSION}.rbz", f"su2mc-core-{VERSION}.zip"]
    checksums = "\n".join(f"{hashlib.sha256((OUTPUT/n).read_bytes()).hexdigest()}  {n}" for n in names)
    (OUTPUT / "SHA256SUMS.txt").write_text(checksums + "\n", encoding="utf-8")
    print(f"Packaged {len(names)} artifacts into {OUTPUT}")


if __name__ == "__main__":
    main()
