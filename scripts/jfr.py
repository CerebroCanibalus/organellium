import sys, subprocess, os
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODES = {
    'alloc': 'jfr_alloc.py',
    'cpu': 'jfr_cpu.py',
    'hilos': 'jfr_hilos.py',
    'light': 'jfr_light_frames.py',
    'pilas': 'jfr_pilas.py',
}
def main():
    if len(sys.argv) < 2 or sys.argv[1] not in MODES:
        print("Uso: python jfr.py <modo> [args...]")
        print("Modos:", ", ".join(MODES))
        sys.exit(1)
    mode = sys.argv[1]
    script = os.path.join(ROOT, 'scripts', MODES[mode])
    subprocess.run([sys.executable, script] + sys.argv[2:])
if __name__ == '__main__':
    main()
