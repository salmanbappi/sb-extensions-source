import json
from pathlib import Path
import re
import shutil

REPO_APK_DIR = Path("repo/apk")

shutil.rmtree(REPO_APK_DIR, ignore_errors=True)
REPO_APK_DIR.mkdir(parents=True, exist_ok=True)

artifacts_dir = Path.home().joinpath("apk-artifacts")
source_info_by_pkg: dict[str, list[dict]] = {}

if artifacts_dir.is_dir():
    for apk in artifacts_dir.glob("**/*.apk"):
        apk_name = re.sub(r"-(release|debug)\.apk$", ".apk", apk.name)
        shutil.move(apk, REPO_APK_DIR.joinpath(apk_name))

    for info_file in sorted(artifacts_dir.glob("**/keiyoushi-source-info.json")):
        try:
            info = json.loads(info_file.read_text(encoding="utf-8"))
        except Exception:
            continue
        pkg = info.get("packageName")
        if not pkg:
            continue
        source_info_by_pkg[pkg] = [
            {
                "name": str(s.get("name", "")),
                "lang": str(s.get("lang", "")),
                "id": str(s.get("id", "")),
                "baseUrl": str(s.get("baseUrl", "")),
                "mirrorUrls": list(s.get("mirrorUrls") or []),
            }
            for s in info.get("sources", [])
        ]

if source_info_by_pkg:
    Path("output.json").write_text(
        json.dumps(source_info_by_pkg, ensure_ascii=False),
        encoding="utf-8",
    )
