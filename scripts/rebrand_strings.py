import os
import re
from pathlib import Path

ROOT = Path(r"<embeddium-upstream>")

# Patterns to replace
replacements = [
    # System properties
    (r'embeddium\.enableGameTest', 'organellium.enableGameTest'),
    (r'embeddium\.runAutomatedTests', 'organellium.runAutomatedTests'),
    (r'embeddium\.logBadVertexConsumers', 'organellium.logBadVertexConsumers'),
    (r'embeddium\.mixinTaintEnforceLevel', 'organellium.mixinTaintEnforceLevel'),
    # Files/configs
    (r'embeddium-fingerprint\.json', 'organellium-fingerprint.json'),
    (r'embeddium-mixins\.properties', 'organellium-mixins.properties'),
    # Texture paths
    (r'textures/organellium/', 'textures/organellium/'),
    # JSON key
    (r'"organellium:options"', '"organellium:options"'),
    # Translation keys
    (r'"embeddium\.', '"organellium.'),
    # FML early window provider literal
    (r'"organellium"', '"organellium"'),
]

binary_extensions = {
    ".png", ".jpg", ".jpeg", ".gif", ".bmp", ".ico", ".ogg", ".wav", ".mp3",
    ".class", ".jar", ".zip", ".bin", ".dat", ".ttf", ".otf"
}

for dirpath, dirnames, filenames in os.walk(ROOT):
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
        for pattern, replacement in replacements:
            new_content = re.sub(pattern, replacement, new_content)
        if new_content != content:
            print(f"Updating {filepath.relative_to(ROOT)}")
            with open(filepath, "w", encoding="utf-8") as f:
                f.write(new_content)

print("Done.")
