"""Collect exactly the tested packages for a GitHub Release, before signing."""
from pathlib import Path
import shutil

import homebrew_cask
import homebrew_formula
import verify_distribution
import version


ROOT = Path(__file__).resolve().parents[1]


def library_modules(root: Path = ROOT) -> list[str]:
    """The modules whose build file applies the library convention."""
    return sorted(path.parent.name for path in root.glob("syncr-*/build.gradle.kts")
                  if 'id("syncr.library")' in path.read_text(encoding="utf-8"))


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
    libraries = [f"{module}-{release}.{kind}" for module in library_modules() for kind in ("jar", "module")]
    unexpected = {path.name for path in (downloads / "libraries").iterdir()} - set(libraries)
    if unexpected:
        raise ValueError(f"Unexpected libraries: {sorted(unexpected)}")
    digests = [f"{verify_distribution.digest(copy('libraries', name).read_bytes())}  {name}\n" for name in libraries]
    (destination / f"syncr-{release}-libraries.sha256").write_text("".join(digests), encoding="utf-8")
    homebrew_formula.write(release, cli, destination / "syncr.rb")
    homebrew_cask.write(release, app, destination / "syncr-app.rb")


if __name__ == "__main__":
    stage(Path("downloaded"), Path("build/publish"), version.read())
