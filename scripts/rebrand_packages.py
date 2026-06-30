import os
import shutil
from pathlib import Path

ROOT = Path(r"<embeddium-upstream>")

# 1. Move directory trees
moves = [
    ("src/main/java/team/visceral/organellium", "src/main/java/team/visceral/organellium"),
    ("src/gametest/java/team/visceral/organellium", "src/gametest/java/team/visceral/organellium"),
    ("src/main/java/team/visceral/organellium/integrity", "src/main/java/team/visceral/organellium/integrity"),
    ("src/main/java/team/visceral/organellium/compat/sodium", "src/main/java/team/visceral/organellium/compat/sodium"),
    ("buildSrc/src/main/java/team/visceral/organellium/gradle", "buildSrc/src/main/java/team/visceral/organellium/gradle"),
    ("buildSrc/src/main/kotlin/team/visceral/organellium/gradle", "buildSrc/src/main/kotlin/team/visceral/organellium/gradle"),
]

for src_rel, dst_rel in moves:
    src = ROOT / src_rel
    dst = ROOT / dst_rel
    if src.exists():
        print(f"Moving {src_rel} -> {dst_rel}")
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(src), str(dst))

# 2. Replace text in files (skipping binary files)
replacements = [
    ("team.visceral.organellium", "team.visceral.organellium"),
    ("team/visceral/organellium", "team/visceral/organellium"),
    ("team.visceral.organellium.integrity", "team.visceral.organellium.integrity"),
    ("team/visceral/organellium/integrity", "team/visceral/organellium/integrity"),
    ("team.visceral.organellium.compat.sodium", "team.visceral.organellium.compat.sodium"),
    ("team/visceral/organellium/compat/sodium", "team/visceral/organellium/compat/sodium"),
    ("organellium-mixins.properties", "organellium-mixins.properties"),
    ("organellium.accesswidener", "organellium.accesswidener"),
    ("organellium-refmap.json", "organellium-refmap.json"),
]

binary_extensions = {
    ".png", ".jpg", ".jpeg", ".gif", ".bmp", ".ico", ".ogg", ".wav", ".mp3",
    ".class", ".jar", ".zip", ".bin", ".dat", ".ttf", ".otf"
}

for dirpath, dirnames, filenames in os.walk(ROOT):
    # skip .git
    if ".git" in dirpath:
        continue
    for filename in filenames:
        ext = os.path.splitext(filename)[1].lower()
        if ext in binary_extensions:
            continue
        filepath = Path(dirpath) / filename
        try:
            with open(filepath, "r", encoding="utf-8") as f:
                content = f.read()
        except (UnicodeDecodeError, PermissionError):
            continue
        new_content = content
        for old, new in replacements:
            new_content = new_content.replace(old, new)
        if new_content != content:
            print(f"Updating {filepath.relative_to(ROOT)}")
            with open(filepath, "w", encoding="utf-8") as f:
                f.write(new_content)

# 3. Clean up empty leftover directories
for src_rel, _ in moves:
    src = ROOT / src_rel
    if src.exists() and not any(src.iterdir()):
        src.rmdir()
        # also remove empty parents up to src/main/java/org/embeddedt etc.
        parent = src.parent
        while parent != ROOT and parent.exists() and not any(parent.iterdir()):
            parent.rmdir()
            parent = parent.parent

print("Done.")
