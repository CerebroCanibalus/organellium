import os
import shutil
from pathlib import Path

ROOT = Path(r"<embeddium-upstream>")

# Fix main/java: team/visceral/organellium/embeddium/* should be team/visceral/organellium/*
source_dir = ROOT / "src/main/java/team/visceral/organellium/embeddium"
target_dir = ROOT / "src/main/java/team/visceral/organellium"

if source_dir.exists():
    for item in source_dir.iterdir():
        target = target_dir / item.name
        if target.exists():
            # merge: move children
            if item.is_dir():
                for child in item.iterdir():
                    child_target = target / child.name
                    if child_target.exists():
                        raise RuntimeError(f"Collision: {child_target}")
                    shutil.move(str(child), str(child_target))
                item.rmdir()
            else:
                raise RuntimeError(f"Collision: {target}")
        else:
            shutil.move(str(item), str(target))
    source_dir.rmdir()

print("Fixed package layout.")
