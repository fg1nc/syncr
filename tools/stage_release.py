"""Collect exactly the tested packages for a GitHub Release, before signing."""
from pathlib import Path
import shutil

import homebrew_cask
import homebrew_formula
import verify_distribution
import version


def stage(downloads: Path, destination: Path, release: str) -> None:
    destination.mkdir(parents=True, exist_ok=False)

    def copy(job: str, name: str) -> Path:
        return Path(shutil.copyfile(downloads / job / name, destination / name))

    for platform in ("linux-x86_64", "macos-aarch64", "windows-x86_64"):
        job = f"distribution-{platform}"
        name = f"syncr-{release}-{platform}"
        archive = copy(job, name + ".zip")
        copy(job, name + ".zip.sha256")
        copy(job, name + ".sbom.cdx.json")
        if verify_distribution.verify(archive)["version"] != release:
            raise ValueError(f"Unexpected version in {archive}")

    def checked(job: str, name: str) -> str:
        archive = copy(job, name)
        manifest = copy(job, name + ".sha256")
        digest = verify_distribution.digest(archive.read_bytes())
        if manifest.read_text(encoding="utf-8").splitlines() != [f"{digest}  {name}"]:
            raise ValueError(f"Checksum mismatch for {name}")
        return digest

    cli = checked("native-macos-aarch64", homebrew_formula.ARCHIVE.format(version=release))
    app = checked("app-macos-aarch64", homebrew_cask.ARCHIVE.format(version=release))
    checked("app-macos-aarch64", f"syncr-{release}-macos-aarch64.dmg")
    checked("app-windows-x86_64", f"syncr-{release}-windows-x86_64-app.zip")
    homebrew_formula.write(release, cli, destination / "syncr.rb")
    homebrew_cask.write(release, app, destination / "syncr-app.rb")


if __name__ == "__main__":
    stage(Path("downloaded"), Path("build/publish"), version.read())
