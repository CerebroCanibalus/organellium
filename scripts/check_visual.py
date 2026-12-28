import sys, subprocess, os
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODES = {
    'dia': 'dia_check.py',
    'mob': 'mob_check.py',
    'particula': 'particula_check.py',
    'estres': 'estres_check.py',
    'planicie': 'planicie_check.py',
    'reemplazo': 'reemplazo_check.py',
}
def main():
    if len(sys.argv) < 2 or sys.argv[1] not in MODES:
        print("Uso: python check_visual.py <modo> [args...]")
        print("Modos:", ", ".join(MODES))
        sys.exit(1)
    mode = sys.argv[1]
    script = os.path.join(ROOT, 'scripts', MODES[mode])
    subprocess.run([sys.executable, script] + sys.argv[2:])
if __name__ == '__main__':
    main()
