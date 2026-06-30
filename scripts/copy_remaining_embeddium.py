import os
import shutil
from pathlib import Path

ROOT = Path(r'<embeddium-upstream>')
SRC = ROOT / 'src/main/java/org/embeddedt/embeddium'
DST = ROOT / 'src/main/java/team/visceral/organellium'

for src in SRC.rglob('*'):
    rel = src.relative_to(SRC)
    dst = DST / rel
    dst.parent.mkdir(parents=True, exist_ok=True)
    if src.is_file():
        if dst.exists():
            dst.unlink()
        shutil.copy2(src, dst)
    else:
        dst.mkdir(parents=True, exist_ok=True)

shutil.rmtree(SRC)

for file in (ROOT / 'src/main/java').rglob('*'):
    if file.is_file():
        try:
            content = file.read_text(encoding='utf-8')
            new_content = content.replace('org.embeddedt.embeddium', 'team.visceral.organellium').replace('org/embeddedt/embeddium', 'team/visceral/organellium')
            if new_content != content:
                file.write_text(new_content, encoding='utf-8')
        except UnicodeDecodeError:
            pass

print('done')
