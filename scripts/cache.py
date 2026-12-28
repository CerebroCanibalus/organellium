import sys, subprocess, os
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODES = {
    'dump': 'cache_dump.py',
    'hit': 'cache_hit.py',
    'por_secY': 'cache_por_secY.py',
    'revisita': 'cache_revisita.py',
    'tile': 'cache_tile.py',
}
def main():
    if len(sys.argv) < 2 or sys.argv[1] not in MODES:
        print("Uso: python cache.py <modo> [args...]")
        print("Modos:", ", ".join(MODES))
        sys.exit(1)
    mode = sys.argv[1]
    script = os.path.join(ROOT, 'scripts', MODES[mode])
    subprocess.run([sys.executable, script] + sys.argv[2:])
if __name__ == '__main__':
    main()
